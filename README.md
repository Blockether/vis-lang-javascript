# vis-lang-javascript

A native Rust extension for JavaScript and TypeScript projects. It uses the project’s own test runner and keeps one Node or Bun REPL per project in the session.

## Install

Install Node 22.18+ or Bun 1.4.5+, then run:

```sh
vis-agent extension install Blockether/vis-lang-javascript
```

Review the package and reload extensions. Use `runtime="node"` or `runtime="bun"` to override [project selection](docs/toolchain.md).

## Tools

- `js.run_tests()` runs Vitest or Jest if declared, otherwise `node --test` or `bun test`. Use `paths` and `keyword` to select tests. Read `is_passed`, `failures` and `output` on the result.
- `js.repl_start()` starts a REPL. A second start keeps the running process. Use `cwd` to choose the project and `env_file` to load project variables.
- `js.repl_eval(code="const n: number = 40")` defines a value. `js.repl_eval(code="n + 2")` returns `42`. Output and errors are separate fields.
- `js.repl_status()` checks the process without starting one. `js.repl_stop()` stops it.

For Nest, build the app and pass `nest="auto"` or a path to its built entry to `repl_start`. Lifecycle hooks wait for `await app.init()` unless you pass `init=true`.

## Development

```sh
cargo test --locked -j2
node tests/driver.mjs node
node tests/driver.mjs bun
```

For the Nest tests, run `npm ci` and `npm run build` in `tests/fixtures/nest-app`, then add `--nest` to either driver command. With a separate `VIS_HOME` containing Vis, a session runtime and the native package, run `node tests/mcp.mjs node bun` to measure warm calls through Vis.
