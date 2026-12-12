# vis-lang-javascript guidance

JavaScript and TypeScript tests and REPL for Node.js and Bun.

## Invariants

- Do not use a local parser or a tree-sitter dependency.
- Keep one copy of the Node and Bun REPL driver in `src/driver/`.
  The tools require Node 22.18 or Bun 1.4.5 or later.
- Keep one REPL per project across sandbox restarts (`tests/mcp.mjs`); never replace a live REPL.

## Decide

- Change a result shape -> extend `vis-lang`; do not add a local shape.
- Select a runtime (`src/runtime.rs`) -> use Bun for `bun.lock`, `bun.lockb` or `"packageManager": "bun@..."`; otherwise use Node.
- Run tests -> use declared Jest or Vitest from `node_modules/.bin`; otherwise use `bun test` on Bun or `node --test` on Node (`src/runner.rs`).
- Evaluate code -> use `core.mjs`; on Bun, use `Bun.Transpiler` (`replMode`) and `vm.runInThisContext`.
- Load the optional NestJS profile (`nest.cjs`) -> find its built entry with `src/runtime.rs`.

## Commands

- Format and lint -> `cargo fmt --check` and `cargo clippy --locked -j2 --all-targets -- -D warnings`.
- Test -> `cargo test --locked -j2`, `node tests/driver.mjs node`, `node tests/driver.mjs bun`.
