# vis-lang-javascript guidance

JavaScript and TypeScript tests and REPL for Node.js and Bun.

## Invariants

- `src/vis_lang_javascript/` is ordinary Python. Only `extension.py` mentions Vis. No local parser or tree-sitter.
- Keep one copy of the Node and Bun REPL driver in `babashka/resources/vis_lang_javascript/`.
  The Python installer copies it from its declared source paths. Node 22.18 or Bun 1.4.5 minimum.
- Keep one REPL per project across sandbox restarts (`test_repl.py`); never replace a live REPL.

## Decide

- Change a result shape -> extend `vis-lang-interface`; do not add a local shape.
- Select a runtime (`runtimes.py`) -> use Bun for `bun.lock`, `bun.lockb` or `"packageManager": "bun@..."`; otherwise use Node.
- Run tests -> use declared Jest or Vitest from `node_modules/.bin`; otherwise use `bun test` on Bun or `node --test` on Node (`test_runner.py`).
- Evaluate code -> use `core.mjs`; on Bun, use `Bun.Transpiler` (`replMode`) and `vm.runInThisContext`.
- Interrupt an eval -> make its next I/O call fail (`cancel.cjs`).
- Load the optional NestJS profile (`nest.cjs`) -> find its built entry with `nest.py`.
- Export a method -> set an explicit Activity presentation with a capitalized English label.

## Commands

- Format and lint -> ruff.
- Test -> `uv run pytest tests -q`.
