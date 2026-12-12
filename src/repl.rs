//! One live shell per project in the session worker. Never hold a call across tools.
use crate::{fault, runtime, text};
use serde_json::{Value, json};
use std::{
    cell::RefCell,
    collections::{BTreeMap, HashMap},
    fs,
    path::{Path, PathBuf},
    rc::Rc,
    time::{Duration, Instant},
};
use tokio::{sync::Mutex, time::sleep};
use vis_extension::{
    CallContext, Error, Result, encode_result,
    services::{ShellHandle, ShellTask},
};
use vis_lang::{ReplResult, ReplSession};

struct Live {
    dir: PathBuf,
    command: Vec<String>,
    profile: Value,
    variables: BTreeMap<String, String>,
    ready: Value,
    shell: Option<ShellHandle>,
    seq: u64,
    outstanding: Option<PathBuf>,
}
impl Drop for Live {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.dir);
    }
}
type Slot = Rc<Mutex<Option<Live>>>;
thread_local! {static PROJECTS:RefCell<HashMap<PathBuf,Slot>>=RefCell::new(HashMap::new());}

// Return the shell to its owner even when the caller cancels an evaluation.
struct Bound<'a, 'b> {
    handle: &'a mut Option<ShellHandle>,
    task: Option<ShellTask<'b>>,
}
impl Drop for Bound<'_, '_> {
    fn drop(&mut self) {
        *self.handle = self.task.take().map(ShellTask::detach)
    }
}
impl<'a, 'b> Bound<'a, 'b> {
    fn new(handle: &'a mut Option<ShellHandle>, cx: &'b CallContext) -> Self {
        let task = handle.take().map(|h| h.attach(cx));
        Self { task, handle }
    }
    fn shell(&mut self) -> Result<&mut ShellTask<'b>> {
        self.task.as_mut().ok_or(Error::Closed)
    }
}

pub async fn call(cx: &CallContext, op: &str, root: &Path, args: &Value) -> Result<Value> {
    let slot = PROJECTS.with(|m| m.borrow_mut().entry(root.into()).or_default().clone());
    let mut active = slot.try_lock().map_err(|_| Error::Busy)?;
    if let Some(live) = active.as_mut()
        && (op != "repl_eval" || !live.dir.join("live").exists())
    {
        let stopped = Bound::new(&mut live.shell, cx)
            .shell()?
            .wait(Some(Duration::from_millis(2)))
            .await?;
        if stopped {
            *active = None;
        }
    }
    let id = root.to_string_lossy().into_owned();
    match op {
        "repl_start" => {
            let requested = text(args, "runtime");
            let selected = runtime::select(root, requested)?;
            let profile = runtime::profile(root, args)?;
            let mut vars = match text(args, "env_file") {
                "" => BTreeMap::new(),
                name => runtime::variables(&fs::read_to_string(root.join(name))?),
            };
            vars.extend(
                cx.host_call::<BTreeMap<String, String>>("hook-env", ())
                    .await?,
            );
            if let Some(live) = active.as_ref() {
                if (!matches!(requested, "" | "auto") && live.ready["runtime"] != selected)
                    || live.variables != vars
                    || live.profile != profile
                {
                    return Err(fault(
                        "A different REPL is running. Stop it before changing its settings.",
                    ));
                }
            } else {
                *active = Some(start(cx, root, selected, vars, profile).await?);
            }
        }
        "repl_stop" => {
            if let Some(live) = active.as_mut() {
                Bound::new(&mut live.shell, cx).shell()?.cancel().await?;
            }
            *active = None;
        }
        "repl_eval" => {
            return eval(
                cx,
                active
                    .as_mut()
                    .ok_or_else(|| fault("Start the REPL first"))?,
                args,
                id,
            )
            .await;
        }
        "repl_status" => (),
        _ => return Err(Error::BadArguments),
    }
    let (command, detail) = active
        .as_ref()
        .map(|l| {
            let mut detail = format!(
                "{} {}",
                text(&l.ready, "runtime"),
                text(&l.ready, "version")
            );
            let setup = &l.ready["setup"];
            if let Some(module) = setup["module"].as_str() {
                let state = if setup["init"] == true {
                    "initialized"
                } else {
                    "hooks deferred"
                };
                detail.push_str(&format!(", Nest {module}, {state}"));
            }
            (l.command.clone(), detail)
        })
        .unwrap_or_else(|| (vec![], "stopped".into()));
    encode_result(ReplSession {
        language: "javascript".into(),
        directory: id.clone(),
        id,
        is_running: active.is_some(),
        command,
        detail,
    })
}

async fn answer(cx: &CallContext, path: &Path, limit: Duration) -> Result<Option<Value>> {
    let start = Instant::now();
    loop {
        cx.check_cancelled()?;
        match fs::read(path) {
            Ok(bytes) => {
                let _ = fs::remove_file(path);
                return serde_json::from_slice(&bytes)
                    .map(Some)
                    .map_err(|_| Error::InvalidResult);
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
            Err(e) => return Err(e.into()),
        }
        if start.elapsed() >= limit {
            return Ok(None);
        }
        sleep(Duration::from_millis(if start.elapsed().as_millis() < 25 {
            1
        } else {
            10
        }))
        .await;
    }
}

async fn start(
    cx: &CallContext,
    root: &Path,
    selected: &str,
    variables: BTreeMap<String, String>,
    profile: Value,
) -> Result<Live> {
    let scratch = variables
        .get("VIS_SESSION_TMPDIR")
        .ok_or_else(|| fault("Missing session scratch"))?;
    let dir = Path::new(scratch).join(format!(
        "js-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos()
    ));
    let program = runtime::program(root, selected)?;
    fs::create_dir(&dir)?;
    let mut command = vec![program];
    if selected == "bun" {
        command.push("--no-env-file".into())
    }
    command.push(dir.join("driver.mjs").to_string_lossy().into_owned());
    let mut live = Live {
        dir,
        command,
        variables,
        profile,
        ready: Value::Null,
        shell: None,
        seq: 0,
        outstanding: None,
    };
    macro_rules! copy_driver {($($file:literal),*)=>{$(fs::write(live.dir.join($file),include_bytes!(concat!("driver/",$file)))?;)*}}
    copy_driver!("core.mjs", "resolve.mjs", "cancel.cjs", "nest.cjs");
    fs::write(live.dir.join("driver.mjs"), include_bytes!("driver.mjs"))?;
    fs::write(live.dir.join("profile.json"), live.profile.to_string())?;
    #[cfg(not(windows))]
    let shell = cx.bash("exec");
    #[cfg(windows)]
    let shell = cx.powershell("&");
    let mut shell = shell
        .args(live.command.clone())
        .cwd(root.to_string_lossy())
        .stdin_open(true)
        .wait(Some(Duration::ZERO));
    for (key, value) in &live.variables {
        shell = shell.env(key, value);
    }
    let mut task = shell
        .env("VIS_LANG_RENDEZVOUS", live.dir.to_string_lossy())
        .await?;
    let start = Instant::now();
    let limit = Duration::from_secs(if live.profile.is_null() { 20 } else { 120 });
    let result = async {
        loop {
            cx.check_cancelled()?;
            if live.dir.join("failed").exists() {
                return Err(fault(text(&runtime::json(live.dir.join("failed")), "exc")));
            }
            if live.dir.join("live").exists() {
                let ready = runtime::json(live.dir.join("live"));
                if ready["runtime"] != selected {
                    return Err(Error::InvalidResult);
                }
                let min = if selected == "bun" {
                    runtime::MIN_BUN
                } else {
                    runtime::MIN_NODE
                };
                let version = text(&ready, "version");
                let mut numbers = version
                    .trim_start_matches('v')
                    .split('.')
                    .map(|s| s.parse::<u32>().unwrap_or_default());
                let actual = (
                    numbers.next().unwrap_or_default(),
                    numbers.next().unwrap_or_default(),
                    numbers.next().unwrap_or_default(),
                );
                if actual < min {
                    return Err(fault(format!(
                        "{selected} {version} is too old. Install {}.{}.{} or later.",
                        min.0, min.1, min.2
                    )));
                }
                return Ok(ready);
            }
            if start.elapsed() > limit {
                return Err(fault("REPL startup timed out"));
            }
            if task.wait(Some(Duration::from_millis(100))).await? {
                return Err(fault(format!(
                    "{selected} exited during startup: {}{}",
                    task.stdout(),
                    task.stderr()
                )));
            }
        }
    }
    .await;
    match result {
        Ok(ready) => {
            live.ready = ready;
            live.shell = Some(task.detach());
            Ok(live)
        }
        Err(e) => {
            let _ = task.cancel().await;
            Err(e)
        }
    }
}

// Cancellation drops the call future. Interrupt its evaluation before the next
// caller can reuse stdin, even if the gateway no longer accepts callbacks.
struct Pending<'a> {
    response: &'a mut Option<PathBuf>,
    dir: &'a Path,
}
impl Drop for Pending<'_> {
    fn drop(&mut self) {
        if let Some(path) = self.response.as_ref()
            && !path.exists()
        {
            let _ = fs::write(self.dir.join("interrupt"), b"!");
        }
    }
}

async fn eval(cx: &CallContext, live: &mut Live, args: &Value, id: String) -> Result<Value> {
    let timeout = args["timeout_ms"].as_u64().unwrap_or(30_000);
    let code = args["code"].as_str().ok_or(Error::BadArguments)?;
    let start = Instant::now();
    live.seq += 1;
    let key = format!("answer-{}", live.seq);
    let response = live.dir.join(&key);
    let mut bound = Bound::new(&mut live.shell, cx);
    let task = bound.shell()?;
    if let Some(previous) = &live.outstanding {
        if answer(cx, previous, Duration::from_secs(5))
            .await?
            .is_none()
        {
            task.cancel().await?;
            return Err(fault("Cancelled evaluation did not stop; REPL ended"));
        }
        live.outstanding = None;
    }
    let pending = live.dir.join("pending");
    fs::write(&pending, json!({"id":key,"code":code}).to_string())?;
    fs::rename(pending, live.dir.join("request"))?;
    live.outstanding = Some(response.clone());
    let guard = Pending {
        response: &mut live.outstanding,
        dir: &live.dir,
    };
    task.send("1\n", false).await?;
    let mut timed_out = false;
    let res = match answer(cx, &response, Duration::from_millis(timeout)).await? {
        Some(v) => v,
        None => {
            timed_out = true;
            fs::write(live.dir.join("interrupt"), b"!")?;
            match answer(cx, &response, Duration::from_secs(5)).await? {
                Some(v) => v,
                None => {
                    task.cancel().await?;
                    return Err(fault("Evaluation did not stop; REPL ended"));
                }
            }
        }
    };
    *guard.response = None;
    let error = if timed_out {
        format!("Evaluation timed out after {timeout} ms")
    } else if let Some(s) = res["syntax"].as_str() {
        format!("{s}\nThe code was not evaluated.")
    } else {
        text(&res, "exc").into()
    };
    encode_result(ReplResult {
        language: "javascript".into(),
        id,
        value: text(&res, "value").into(),
        output: text(&res, "out").into(),
        error,
        duration_ms: start.elapsed().as_millis() as u64,
        is_running: true,
        code: code.trim_end().into(),
        repairs: vec![],
    })
}
