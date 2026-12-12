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
            let cwd = text(&args, "cwd");
            if self.0 == "run_tests" {
                let first = args["paths"]
                    .as_str()
                    .or_else(|| args["paths"].get(0)?.as_str())
                    .unwrap_or_default();
                let root = vis_lang::project_root(
                    &base.join(if cwd.is_empty() { first } else { cwd }),
                    &["package.json", ".git"],
                );
                let selected = runtime::select(&root, text(&args, "runtime"))?;
                return encode_result(runner::run(cx, &root, &args, selected).await?);
            }
            let root = base.join(cwd).canonicalize()?;
            repl::call(cx, self.0, &root, &args).await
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
