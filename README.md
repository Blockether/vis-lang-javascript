# vis-lang-javascript

JavaScript and TypeScript tools for [Vis](https://github.com/Blockether/vis) on Node.js and Bun:
Jest, Vitest, bun test and node:test runs and a managed project REPL. Tests and the REPL use your
project's runtime: Bun when the project has a Bun lockfile or `"packageManager": "bun@…"`, else Node.

## Install

```bash
vis-agent extension install blockether/vis-lang-javascript --global --trust
```

Use Vis 0.8.0 or later. Install Node 22.18 or newer with nvm or put it on `PATH`.
Put Bun 1.4.5 or newer on `PATH` for Bun projects. A `.nvmrc` or `.node-version` file selects an
installed Node version from nvm. With no version file, the tools use Node on `PATH` or the nvm
default.
Install Jest or Vitest in each project that declares it in `package.json`. Projects without
either run on bun test or node:test.

## Select the Vis runtime

Set `vis-agent set runtime python` or `vis-agent set runtime babashka` before you install the extension.
The gateway installs the implementation for that runtime. Use a Vis build that supports Babashka
extensions for a Babashka session. The Babashka implementation does not need Vis Python.
Both implementations need Node.js or Bun for the project.

In a Babashka session, call the same tools with Clojure syntax:

```clojure
(js/run-tests {:paths ["src"] :keyword "parser"})
(js/repl-start {})
(js/repl-eval "1 + 1" {})
(js/repl-stop {})
```

## Use in `py3`

| Tool | Purpose |
| --- | --- |
| `js.run_tests` | Run Vitest, Jest, bun test or node:test. Set `keyword` to filter tests by name. |
| `js.repl_start` | Start a Node or Bun REPL for the project directory. Set `runtime` to choose, `nest` to load a built NestJS app and `env_file` to pass a dotenv file. |
| `js.repl_status` | Check if the project's REPL is active. |
| `js.repl_eval` | Evaluate JavaScript or TypeScript in the active REPL. Declarations stay between calls. |
| `js.repl_stop` | Stop the project's REPL. |

In a Vis session, run this in `py3`:

```python
await js.run_tests(["src"], keyword="parser")
```

See the [JavaScript toolchain reference](docs/toolchain.md) for runner selection, TypeScript
handling and REPL behavior. Results follow the [language contract](https://github.com/Blockether/vis-lang-interface).

## From your code

In a synchronous Vis extension callback, run the tests for the active project and read the number of failures:

```python
from blockether import vis

result = vis.tools.js.run_tests()
print(result.failed)
```

## Development

```bash
npm ci --prefix tests/fixtures/nest-app
uv run pytest tests -q
(cd babashka && bb test)
```

The Babashka suite needs `node` on `PATH`. It tests Bun when `bun` is on `PATH`.
The NestJS tests need the fixture's `node_modules`. For the Babashka NestJS test, build the fixture with
`node node_modules/typescript/bin/tsc -p tsconfig.json` from `tests/fixtures/nest-app` before `bb test`.
Format and lint Python with `uv run ruff format` and `uv run ruff check`.

To check the extension contract and compare results across runtimes, set `VIS_CONTRACT_DIR` to
`packages/vis-contract/resources/vis-contract/schema` in a Vis checkout. Then run
`uv run pytest tests/test_dual_contract.py -q`.
