# vis-lang-javascript guidance

JavaScript and TypeScript tests and REPL for Node.js and Bun.

## Invariants

- Only `extension.py` mentions Vis. No local parser or tree-sitter.
- `driver.mjs` serves both runtimes with one protocol and result shape; Node 22.18 or Bun 1.4.5 minimum.
- Keep one REPL per project across sandbox restarts (`test_repl.py`); never replace a live REPL.

## Decide

- Change a result shape -> extend `vis-lang-interface`; do not add a local shape.
- Run tests -> prefer the project's declared Jest or Vitest over `bun test` or `node --test` (`test_runner.py`).
- Export a method -> set an explicit Activity presentation with a capitalized English label.

## Commands

- Format and lint -> ruff.
- Test -> `uv run pytest tests -q`.
