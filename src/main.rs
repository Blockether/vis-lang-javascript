mod check;
mod format;
mod repl;
mod runner;
mod runtime;
use serde_json::Value;
use vis_extension::{CallContext, Error, Extension, HandlerFuture, Result, Tool, encode_result};

struct Method(&'static str);
impl Tool for Method {
    fn id(&self) -> &'static str {
        self.0
    }
    fn namespace(&self) -> Option<&'static str> {
        Some("js")
    }
    fn call<'a>(&'a self, cx: &'a CallContext, args: Value) -> HandlerFuture<'a> {
        Box::pin(async move {
            let base = cx
                .session_root()
                .await?
                .ok_or_else(|| fault("Missing session root"))?;
            if self.0 == "format" {
                return encode_result(format::run(cx, &base, &args).await?).map(vis_lang::present);
            }
            let cwd = text(&args, "cwd");
            if matches!(self.0, "check" | "run_tests") {
                let first = args["paths"]
                    .as_str()
                    .or_else(|| args["paths"].get(0)?.as_str())
                    .unwrap_or_default();
                let start = base.join(if cwd.is_empty() { first } else { cwd });
                let start = start.canonicalize().unwrap_or(start);
                let here = if start.is_file() {
                    start.parent().unwrap_or(&start)
                } else {
                    &start
                };
                let root = if self.0 == "check" {
                    check::scope(here)
                        .find(|path| check::recognized(path))
                        .unwrap_or(here)
                        .to_owned()
                } else {
                    vis_lang::project_root(&start, &["package.json", ".git"])
                };
                if self.0 == "check" {
                    return encode_result(check::run(cx, &root, &args).await?)
                        .map(vis_lang::present);
                }
                let selected = runtime::select(&root, text(&args, "runtime"))?;
                return encode_result(runner::run(cx, &root, &args, selected).await?)
                    .map(vis_lang::present);
            }
            let root = base.join(cwd).canonicalize()?;
            if self.0 == "repl_eval" && args["code"].is_string() {
                repl::warm(cx, &root).await;
            }
            repl::call(cx, self.0, &root, &args)
                .await
                .map(vis_lang::present)
        })
    }
}
fn text<'a>(args: &'a Value, key: &str) -> &'a str {
    args[key].as_str().unwrap_or_default()
}
fn fault(message: impl Into<String>) -> Error {
    Error::fault("javascript", message, None)
}
fn main() -> Result<()> {
    let worker = [
        "check",
        "format",
        "run_tests",
        "repl_start",
        "repl_status",
        "repl_eval",
        "repl_stop",
    ]
    .into_iter()
    .fold(Extension::new(), |worker, id| worker.tool(Method(id)));
    vis_extension::serve(worker)
}
