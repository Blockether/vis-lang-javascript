"""Vis entrypoint. The tools themselves live in vis_lang_javascript."""

import os
import shutil
from pathlib import Path

from blockether import vis
from vis_lang_interface import presentation

from vis_lang_javascript.runtimes import nvm_directory
from vis_lang_javascript.tools import JavaScriptTools

extension = vis.Extension(
    name="vis-lang-javascript",
    description="JavaScript and TypeScript tools on Node.js and Bun: test runs and a managed REPL.",
    version="0.3.0",
    alias="js",
)


def _bind(
    name,
    label,
    build,
    *,
    tag: vis.types.ToolTag = "observation",
    show_start=True,
    describe=None,
):
    """Attach one Activity presentation to a method of JavaScriptTools."""
    setattr(
        JavaScriptTools,
        name,
        extension.method(
            tag=tag,
            activity=presentation.activity(
                label, build, show_start=show_start, describe=describe
            ),
        )(getattr(JavaScriptTools, name)),
    )


_bind(
    "run_tests",
    "Run JavaScript tests",
    lambda result: presentation.test_presentation("Run JavaScript tests", result),
    tag="verification",
)
_bind(
    "repl_start",
    "Start JavaScript REPL",
    lambda result: presentation.session_presentation("Start JavaScript REPL", result),
    tag="mutation",
)
_bind(
    "repl_status",
    "Check JavaScript REPL",
    lambda result: presentation.session_presentation("Check JavaScript REPL", result),
    show_start=False,
)
_bind(
    "repl_stop",
    "Stop JavaScript REPL",
    lambda result: presentation.session_presentation("Stop JavaScript REPL", result),
    tag="mutation",
    show_start=False,
)
_bind(
    "repl_eval",
    "Evaluate in JavaScript REPL",
    lambda result: presentation.repl_presentation(
        "Evaluate in JavaScript REPL", result
    ),
    tag="mutation",
    describe=presentation.code_argument("javascript"),
)

PROMPT = """JavaScript and TypeScript (Node.js or Bun):
- Test -> js.run_tests (project runner, not shell).
- Start or reuse a REPL for this directory -> js.repl_start (NestJS: nest="auto").
- Check for a live REPL -> js.repl_status (it persists between calls).
- Evaluate in that REPL -> js.repl_eval (require() or await import()).
- Stop the REPL -> js.repl_stop.
- Need arguments or options -> doc(tool)."""


def _home(program):
    """The installation that `program` on PATH belongs to, or None."""
    found = shutil.which(program)
    return Path(os.path.realpath(found)).parents[1] if found else None


for home, label in (
    (_home("node"), "Node.js"),
    (_home("bun"), "Bun"),
    (nvm_directory() / "versions" / "node", "Node.js from nvm"),
):
    if home is not None and home.is_dir():
        extension.grant(home, reason=f"Run {label} for REPLs and tests.")

extension.expose(
    JavaScriptTools(workspace_root=vis.context.workspace_root),
    name="js",
)
extension.prompt = PROMPT
