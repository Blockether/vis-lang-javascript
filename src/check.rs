//! Read-only checks with the project's installed ESLint, Biome and TypeScript.
use std::{
    path::{Path, PathBuf},
    time::Duration,
};

use serde_json::Value;
use vis_extension::{CallContext, Result};
use vis_lang::{Diagnostic, Level, LintResult, ToolRun};

use crate::{fault, runner::Scratch, runtime};

pub(crate) const BIOME_CONFIGS: &[&str] = &["biome.json", "biome.jsonc"];

pub(crate) const MARKERS: &[&str] = &[
    "package.json",
    "tsconfig.json",
    "jsconfig.json",
    "bun.lock",
    "bun.lockb",
    "eslint.config.js",
    "eslint.config.mjs",
    "eslint.config.cjs",
    "eslint.config.ts",
    "eslint.config.mts",
    "eslint.config.cts",
    ".eslintrc",
    ".eslintrc.js",
    ".eslintrc.cjs",
    ".eslintrc.json",
    ".eslintrc.yaml",
    ".eslintrc.yml",
];

/// Look no farther than the first repository boundary for project-owned files.
pub(crate) fn scope(start: &Path) -> impl Iterator<Item = &Path> {
    start.ancestors().scan(false, |ended, path| {
        if *ended {
            return None;
        }
        *ended = path.join(".git").exists();
        Some(path)
    })
}

pub(crate) fn recognized(path: &Path) -> bool {
    MARKERS
        .iter()
        .chain(BIOME_CONFIGS)
        .any(|marker| path.join(marker).is_file())
}

pub(crate) fn binary(root: &Path, name: &str) -> Option<String> {
    let name = if cfg!(windows) {
        format!("{name}.cmd")
    } else {
        name.into()
    };
    scope(root)
        .map(|dir| dir.join("node_modules/.bin").join(&name))
        .find(|bin| bin.is_file())
        .map(|bin| bin.to_string_lossy().into_owned())
}

fn ts_config(root: &Path) -> Option<PathBuf> {
    scope(root)
        .flat_map(|dir| [dir.join("tsconfig.json"), dir.join("jsconfig.json")])
        .find(|config| config.is_file())
}

fn lint_expected(root: &Path) -> bool {
    scope(root).any(|dir| {
        let manifest = runtime::json(dir.join("package.json"));
        declares(&manifest, "eslint")
            || manifest.get("eslintConfig").is_some()
            || MARKERS
                .iter()
                .filter(|name| name.contains("eslint"))
                .any(|name| dir.join(name).is_file())
    })
}

fn declares(manifest: &Value, tool: &str) -> bool {
    ["dependencies", "devDependencies", "peerDependencies"]
        .iter()
        .any(|kind| manifest[kind][tool].is_string())
}

fn coverage(level: Level, message: impl Into<String>) -> Diagnostic {
    Diagnostic {
        level,
        rule: "check/coverage".into(),
        message: message.into(),
        ..Diagnostic::default()
    }
}

pub async fn run(cx: &CallContext, root: &Path, args: &Value) -> Result<LintResult> {
    let timeout = match args.get("timeout_s") {
        None | Some(Value::Null) => 120,
        Some(value) => value
            .as_u64()
            .filter(|n| *n > 0)
            .ok_or_else(|| fault("timeout_s must be a positive integer"))?,
    };
    crate::repl::warm(cx, root).await;
    let eslint = binary(root, "eslint");
    let biome = binary(root, "biome");
    let config = ts_config(root);
    let tsc = config.as_ref().and_then(|_| binary(root, "tsc"));
    let mut diagnostics = Vec::new();
    let mut commands = Vec::new();
    let mut files = 0;
    let mut ran = false;
    let launch = if eslint.is_some() || biome.is_some() || tsc.is_some() {
        // Use the project Node for npm shims, even in a Bun project.
        Some(runtime::launch(cx, root, "node").await?)
    } else {
        None
    };
    if let (Some(eslint), Some(launch)) = (eslint, &launch) {
        let argv = vec![eslint, "--format".into(), "json".into(), ".".into()];
        let output = invoke(cx, root, launch, argv, timeout).await?;
        (files, diagnostics) = lint_findings(root, &output);
        diagnostics.push(coverage(
            if files == 0 {
                Level::Warning
            } else {
                Level::Info
            },
            format!("ESLint: reported {files} files in the project directory"),
        ));
        commands.push(output.command);
        ran = true;
    } else {
        let level = if lint_expected(root) {
            Level::Warning
        } else {
            Level::Info
        };
        diagnostics.push(coverage(
            level,
            "ESLint: skipped; no project-local executable",
        ));
    }
    if let (Some(biome), Some(launch)) = (biome, &launch) {
        let argv = vec![biome, "lint".into(), "--reporter=json".into(), ".".into()];
        let output = invoke(cx, root, launch, argv, timeout).await?;
        let (count, findings) = biome_findings(root, &output);
        files = files.max(count);
        diagnostics.extend(findings);
        diagnostics.push(coverage(
            if count == 0 {
                Level::Warning
            } else {
                Level::Info
            },
            format!("Biome: reported {count} files in the project directory"),
        ));
        commands.push(output.command);
        ran = true;
    } else {
        let expected = scope(root).any(|dir| {
            BIOME_CONFIGS.iter().any(|name| dir.join(name).is_file())
                || declares(&runtime::json(dir.join("package.json")), "@biomejs/biome")
        });
        diagnostics.push(coverage(
            if expected {
                Level::Warning
            } else {
                Level::Info
            },
            "Biome: skipped; no project-local executable",
        ));
    }
    match (config, tsc, launch) {
        (Some(config), Some(tsc), Some(launch)) => {
            let scratch = Scratch::new(cx, "check").await?;
            let argv = vec![
                tsc,
                "--noEmit".into(),
                "--pretty".into(),
                "false".into(),
                "--project".into(),
                config.to_string_lossy().into_owned(),
                "--incremental".into(),
                "--diagnostics".into(),
                "--tsBuildInfoFile".into(),
                scratch
                    .path()
                    .join("check.tsbuildinfo")
                    .to_string_lossy()
                    .into_owned(),
            ];
            let output = invoke(cx, root, &launch, argv, timeout).await?;
            diagnostics.extend(type_findings(root, &output));
            let files = type_files(&output);
            let config = relative(root, &config);
            diagnostics.push(match files {
                Some(n) if n > 0 => coverage(
                    Level::Info,
                    format!("TypeScript: checked {config} ({n} files including libraries)"),
                ),
                _ => coverage(
                    Level::Warning,
                    format!("TypeScript: no files reported for {config}"),
                ),
            });
            commands.push(output.command);
            ran = true;
        }
        (Some(_), _, _) => diagnostics.push(coverage(
            Level::Warning,
            "TypeScript: skipped; no project-local tsc",
        )),
        (None, _, _) => {
            let expected = scope(root)
                .any(|dir| declares(&runtime::json(dir.join("package.json")), "typescript"));
            diagnostics.push(coverage(
                if expected {
                    Level::Warning
                } else {
                    Level::Info
                },
                "TypeScript: skipped; no tsconfig.json or jsconfig.json",
            ));
        }
    }
    if !ran {
        diagnostics.push(coverage(Level::Warning, "No project checks ran"));
    }
    diagnostics.sort_by(|a, b| (&a.path, a.line, a.column).cmp(&(&b.path, b.line, b.column)));
    let clean = ran
        && diagnostics
            .iter()
            .all(|row| row.rule == "check/coverage" && row.level == Level::Info);
    let mut result = LintResult::of("javascript", files, diagnostics);
    result.is_clean = clean;
    result.chosen_by = "project".into();
    if commands.len() == 1 {
        result.command = commands.pop().unwrap_or_default();
    }
    Ok(result)
}

async fn invoke(
    cx: &CallContext,
    root: &Path,
    launch: &runtime::Launch,
    argv: Vec<String>,
    timeout: u64,
) -> Result<ToolRun> {
    let mut run = vis_lang::run(cx, argv)
        .cwd(root)
        .timeout(Duration::from_secs(timeout));
    if let Some((name, value)) = launch.env() {
        run = run.env(name, value);
    }
    Ok(run.await?)
}

fn relative(root: &Path, path: &Path) -> String {
    path.strip_prefix(root)
        .unwrap_or(path)
        .to_string_lossy()
        .into_owned()
}

fn failed(tool: &str, run: &ToolRun) -> Diagnostic {
    let output = if run.err.trim().is_empty() {
        &run.out
    } else {
        &run.err
    };
    Diagnostic {
        rule: tool.into(),
        message: format!(
            "{tool} exited with code {} without a usable report: {}",
            run.exit_code,
            output.trim().chars().take(4000).collect::<String>()
        ),
        ..Diagnostic::default()
    }
}

fn lint_findings(root: &Path, run: &ToolRun) -> (u32, Vec<Diagnostic>) {
    let Ok(report) = serde_json::from_str::<Vec<Value>>(&run.out) else {
        return (0, vec![failed("eslint", run)]);
    };
    let number = |value: &Value| {
        value
            .as_u64()
            .and_then(|n| u32::try_from(n).ok())
            .unwrap_or_default()
    };
    let mut diagnostics: Vec<_> = report
        .iter()
        .flat_map(|file| {
            file["messages"]
                .as_array()
                .into_iter()
                .flatten()
                .map(move |row| Diagnostic {
                    path: relative(
                        root,
                        Path::new(file["filePath"].as_str().unwrap_or_default()),
                    ),
                    line: number(&row["line"]),
                    column: number(&row["column"]),
                    level: if row["severity"] == 2 {
                        Level::Error
                    } else {
                        Level::Warning
                    },
                    message: row["message"].as_str().unwrap_or_default().into(),
                    rule: row["ruleId"].as_str().unwrap_or("eslint").into(),
                })
        })
        .collect();
    if !run.is_ok() && !diagnostics.iter().any(|row| row.level == Level::Error) {
        diagnostics.push(failed("eslint", run));
    }
    (u32::try_from(report.len()).unwrap_or(u32::MAX), diagnostics)
}

fn biome_findings(root: &Path, run: &ToolRun) -> (u32, Vec<Diagnostic>) {
    let report = serde_json::from_str::<Value>(&run.out).unwrap_or_default();
    let (Some(rows), Some(summary)) = (
        report["diagnostics"].as_array(),
        report["summary"].as_object(),
    ) else {
        return (0, vec![failed("biome", run)]);
    };
    let files = summary
        .get("unchanged")
        .and_then(Value::as_u64)
        .unwrap_or_default();
    let mut diagnostics: Vec<_> = rows
        .iter()
        .map(|row| {
            let location = &row["location"];
            let path = location["path"]["file"].as_str().unwrap_or_default();
            let (line, column) = biome_position(location).unwrap_or_default();
            Diagnostic {
                path: relative(root, Path::new(path)),
                line,
                column,
                level: match row["severity"].as_str() {
                    Some("information" | "hint") => Level::Info,
                    Some("warning") => Level::Warning,
                    _ => Level::Error,
                },
                message: row["description"].as_str().unwrap_or_default().into(),
                rule: row["category"].as_str().unwrap_or("biome").into(),
            }
        })
        .collect();
    if !run.is_ok() && !diagnostics.iter().any(|row| row.level == Level::Error) {
        diagnostics.push(failed("biome", run));
    }
    (u32::try_from(files).unwrap_or(u32::MAX), diagnostics)
}

fn biome_position(location: &Value) -> Option<(u32, u32)> {
    let offset = usize::try_from(location["span"][0].as_u64()?).ok()?;
    let before = location["sourceCode"].as_str()?.get(..offset)?;
    let line = before.bytes().filter(|&b| b == b'\n').count() + 1;
    let column = before.rsplit('\n').next()?.chars().count() + 1;
    Some((u32::try_from(line).ok()?, u32::try_from(column).ok()?))
}

fn type_files(run: &ToolRun) -> Option<u32> {
    run.out
        .lines()
        .find_map(|row| row.strip_prefix("Files:")?.trim().parse().ok())
}

fn type_findings(root: &Path, run: &ToolRun) -> Vec<Diagnostic> {
    let mut diagnostics: Vec<Diagnostic> = Vec::new();
    for row in run.out.lines().chain(run.err.lines()) {
        let header = row
            .split_once("): error TS")
            .and_then(|(location, problem)| {
                let (path, range) = location.rsplit_once('(')?;
                let (line, column) = range.split_once(',')?;
                Some((
                    relative(root, Path::new(path)),
                    line.parse().ok()?,
                    column.parse().ok()?,
                    problem,
                ))
            })
            .or_else(|| {
                row.strip_prefix("error TS")
                    .map(|problem| (String::new(), 0, 0, problem))
            });
        if let Some((path, line, column, problem)) = header
            && let Some((code, message)) = problem.split_once(": ")
        {
            diagnostics.push(Diagnostic {
                path,
                line,
                column,
                level: Level::Error,
                rule: format!("TS{code}"),
                message: message.into(),
            });
        } else if row.starts_with(' ')
            && let Some(last) = diagnostics.last_mut()
        {
            last.message.push('\n');
            last.message.push_str(row);
        }
    }
    if diagnostics.is_empty() && (!run.is_ok() || type_files(run).is_none()) {
        diagnostics.push(failed("tsc", run));
    }
    diagnostics
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn eslint_counts_files_and_keeps_source_locations() {
        let run = ToolRun { exit_code: 1, out: r#"[{"filePath":"/project/a.js","messages":[{"ruleId":"no-undef","severity":2,"line":2,"column":3,"message":"missing"}]},{"filePath":"/project/b.js","messages":[]}]"#.into(), ..ToolRun::default() };
        let (files, diagnostics) = lint_findings(Path::new("/project"), &run);
        assert_eq!(files, 2);
        assert_eq!(diagnostics.len(), 1);
        assert_eq!(diagnostics[0].path, "a.js");
        assert_eq!(diagnostics[0].column, 3);
        assert_eq!(diagnostics[0].rule, "no-undef");
    }

    #[test]
    fn biome_counts_files_and_keeps_source_locations() {
        let run = ToolRun {
            exit_code: 1,
            out: r#"{"summary":{"changed":0,"unchanged":2},"diagnostics":[{"category":"lint/suspicious/noDebugger","severity":"error","description":"Unexpected debugger statement","location":{"path":{"file":"/project/a.js"},"span":[3,11],"sourceCode":"é\ndebugger;"}}]}"#.into(),
            ..ToolRun::default()
        };
        let (files, diagnostics) = biome_findings(Path::new("/project"), &run);
        assert_eq!(files, 2);
        assert_eq!(diagnostics.len(), 1);
        let diagnostic = &diagnostics[0];
        assert_eq!(diagnostic.path, "a.js");
        assert_eq!((diagnostic.line, diagnostic.column), (2, 1));
        assert_eq!(diagnostic.rule, "lint/suspicious/noDebugger");
    }

    #[test]
    fn tsc_keeps_mixed_diagnostics_and_message_details() {
        let run = ToolRun { exit_code: 2, out: "src/foo (old).ts(4,2): error TS2322: bad type\n  detail\nerror TS2688: missing type library\n".into(), ..ToolRun::default() };
        let diagnostics = type_findings(Path::new("/project"), &run);
        assert_eq!(diagnostics.len(), 2);
        assert_eq!(diagnostics[0].path, "src/foo (old).ts");
        assert_eq!(diagnostics[0].line, 4);
        assert_eq!(diagnostics[0].message, "bad type\n  detail");
        assert_eq!(diagnostics[1].rule, "TS2688");
    }

    #[test]
    fn tsc_diagnostics_distinguish_zero_files_from_a_successful_check() {
        let run = ToolRun {
            out: "Files:         0\nTotal time: 0.01s\n".into(),
            ..ToolRun::default()
        };
        assert_eq!(type_files(&run), Some(0));
        assert!(type_findings(Path::new("."), &run).is_empty());
        let unrecognized = ToolRun::default();
        assert_eq!(type_files(&unrecognized), None);
        assert_eq!(
            type_findings(Path::new("."), &unrecognized)[0].level,
            Level::Error
        );
    }

    #[test]
    fn failed_tools_cannot_look_clean() {
        let run = ToolRun {
            exit_code: 2,
            err: "no configuration".into(),
            ..ToolRun::default()
        };
        assert_eq!(lint_findings(Path::new("."), &run).1[0].level, Level::Error);
        assert_eq!(
            biome_findings(Path::new("."), &run).1[0].level,
            Level::Error
        );
        assert_eq!(type_findings(Path::new("."), &run)[0].level, Level::Error);
    }
}
