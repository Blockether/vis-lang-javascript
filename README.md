# vis-lang-javascript

A native Rust extension for JavaScript and TypeScript projects. It uses the project’s own formatters, checkers and test runners and keeps one Node or Bun REPL per project in the session.

## Install

Install Node 22.18+ or Bun 1.4.5+, then run:

```sh
vis-agent extension install Blockether/vis-lang-javascript
```

Review the package and reload extensions. Use `runtime="node"` or `runtime="bun"` to override [project selection](docs/toolchain.md).

## Tools

```python
checks = await js.check()
print(checks["text"])
print(checks["is_clean"])
```

- `js.check()` runs project-local ESLint, Biome lint and `tsc` without fixing files or emitting code. Its diagnostics say which checks ran or were skipped.
- `js.format(paths="src/app.ts")` writes changes with local Prettier, Biome or Oxfmt. Add `dry=True` to preview. `js.format(source="const n=1", filename="app.ts")` returns formatted source without writing. Neither tool installs dependencies.

- `js.run_tests()` runs Vitest or Jest if declared, otherwise `node --test` or `bun test`. Use `paths` and `keyword` to select tests. Read `is_passed`, `failures` and `output` on the result.
- `js.repl_start()` starts a REPL. A second start keeps the running process. Use `cwd` to choose the project and `env_file` to load project variables.
- `js.repl_eval(code="const n: number = 40")` defines a value. `js.repl_eval(code="n + 2")` returns `42`. Output and errors are separate fields.
- `js.repl_status()` reports `warming`, `ready`, `busy` or `stopped` without starting a process. `js.repl_stop()` stops it.

The first `check`, `run_tests` or `repl_eval` call in a recognized project starts the plain REPL if one is not already running. Tests and checks do not wait for the REPL to finish warming. Set up a custom REPL with `repl_start` before making other JavaScript tool calls.

For Nest, build the app and pass `nest="auto"` or a path to its built entry to `repl_start`. Lifecycle hooks wait for `await app.init()` unless you pass `init=true`.

Use `print(result["text"])` for a summary. Read structured fields such as `result["diagnostics"]` separately.

## Development

```sh
cargo test --locked -j2
node tests/driver.mjs node
node tests/driver.mjs bun
```

For the Nest tests, run `npm ci` and `npm run build` in `tests/fixtures/nest-app`, then add `--nest` to either driver command. With a separate `VIS_HOME` containing Vis, a session runtime and the native package, run `node tests/mcp.mjs node bun` to measure warm calls through Vis.
