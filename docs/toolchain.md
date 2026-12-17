# JavaScript toolchain reference

## Runtime

`js.run_tests` and `js.repl_start` take `runtime`: `"auto"` (the default), `"node"` or `"bun"`.
`"auto"` uses Bun when the project or its nearest parent up to the repository root has
`bun.lock`, `bun.lockb` or `"packageManager": "bun@…"` in `package.json`. Another lockfile or package
manager, or none, means Node. Bun must be on `PATH`.

For Node, the tools look for the nearest `.nvmrc` in the project directory or a parent. The
search stops at the repository root. If no `.nvmrc` exists, the tools look for `.node-version`
in the same directories. Blank lines and comments after `#` are ignored. The file can give a
full or partial version (`v24.11.0`, `24.11`, or `24`) or an nvm alias (`node`, `stable`,
`lts/*`, or a name in nvm's `alias` directory). A partial version selects the newest match.

The tools read the installed versions from `$NVM_DIR/versions/node`, or `~/.nvm/versions/node`
if `NVM_DIR` is not set. If a file requests a version that is not installed, the tools raise
`ToolMissing`. Run `nvm install` in the directory with `.nvmrc`, or give it the version from
`.node-version`. With no version file, the tools use Node on `PATH` or, if it is not there, the
nvm `default` alias. Node must be 22.18 or newer. The selected Node bin directory is first on
`PATH` for Node REPLs, Node tests, Jest, and Vitest.

## Project checks

`js.check(cwd="", timeout=120)` runs project-local `eslint --format json .`,
`biome lint --reporter=json .` and `tsc --noEmit` when present. They use the project’s
Node, even in a Bun project.
The tools must be installed in `node_modules/.bin` in the project or a parent up to
its repository root. No global binaries are used and nothing is installed.

TypeScript uses the nearest `tsconfig.json` or `jsconfig.json`. It checks that
config's files, not a solution build of referenced projects. Incremental metadata
goes into session scratch. The `files` count is the larger of the two linter counts, not a sum.

Coverage diagnostics say which checks ran and why one was skipped. A skipped tool
that the project configures or declares counts as a warning, and no tools running
never counts as clean. `timeout` (seconds) applies to each check separately.

## Formatting

Pass `paths` as a file path or a nonempty list of file paths. All files must exist inside
the session root. Relative paths resolve from `cwd` (default: session root). Directories
and globs are not accepted. Changed files are written unless you pass `dry=True`.
The result reports `changed`, `unchanged`, `lines_added`, `lines_removed` and
whether any files were written (`is_written`).

For in-memory formatting, pass `source` instead of `paths`. Empty source is valid.
Use `filename` to select the parser and help find config (default: `stdin.js`). It never
names a write target. The returned `source` contains the formatted text.

The nearest formatter config wins. At the same level, Biome config takes precedence,
then Oxfmt config, then Prettier config (including the `prettier` key in `package.json`).
If no config exists, exactly one formatter must be installed locally. Binaries must be in
`node_modules/.bin` in the project or a parent up to its repository root. No global binaries
are used and nothing is installed.

## Test runs

`js.run_tests` uses the runner that the project declares in `package.json`:

1. Vitest, from the project's `node_modules/.bin`.
2. Jest, from the project's `node_modules/.bin`.
3. When `package.json` declares neither: bun test on Bun, node:test on Node.

A declared runner wins over `runtime`. Counts and failure locations come from the report that the
runner writes: JSON for Jest and Vitest, JUnit for bun test and node:test. bun test leaves a file
that fails to load out of its report, so that file is counted from its output as one failure. A directory given to node:test runs its `*.test.*` and `*.spec.*`
files.

- `keyword` runs only the tests whose name matches.
- `max_failures` stops Jest, Vitest and bun test after that many failures (`--bail`). node:test has no
  failure limit, so it runs every test.
- `timeout` abandons the run after that many seconds (900 by default).

The tool raises `ToolMissing` when a declared runner is not installed, and `ToolTimeout` when the
run outlives `timeout`.

## REPL

`js.repl_start` starts one `node` or `bun` process for each project directory. `require()` and
`import()` resolve from that directory. The process keeps running across a sandbox restart. A live
REPL is never replaced, because its state is your work. With `runtime="auto"` a live REPL keeps its
runtime. A start on another named runtime is refused. The status shows the live Node version and
its source. If the project now selects a different Node, the status tells you and keeps the live
REPL. Stop it with `js.repl_stop` before you start a REPL on the new version.

The first call to `check`, `run_tests` or `repl_eval` for a directory with a project marker
(such as `package.json`, `tsconfig.json` or `bun.lock`) starts a plain REPL. Checks and
tests do not wait for the REPL to become ready; the first evaluation does. Importing
the extension, asking for status or stopping does not start a process. Auto-start
tries once per project, never loads Nest or dotenv, and never replaces an existing
REPL. Use `repl_start` first if you need custom settings.

`(await js.repl_status())["state"]` is `warming`, `ready`, `busy` or `stopped`.

### Environment

The REPL process gets the variables of Vis, not those of a `.env` file: Node does not read `.env`
by itself, and Bun starts with `--no-env-file`. `env_file` names a dotenv file, relative to `cwd`, whose variables the REPL gets. Lines
are `NAME=value`, optionally after `export`, and variables are not expanded. `NODE_OPTIONS` and
`BUN_OPTIONS` from the file are skipped, because they would load other code into the REPL.

The variables that a `before` op hook on `js.repl_start` adds with `hooks.env` win over the
file. A live REPL with other variables is refused.

### Evaluation

- TypeScript types are stripped before the code runs. On Node 26 and later, syntax that needs
  a transform, such as enums, namespaces with runtime code, and parameter properties, gives an
  error. Use Node 24 or Bun, or compile the code to JavaScript first.
- Declarations stay between calls, and top-level `await` works.
- Load modules with `require()` or `await import()`. On Node, a static `import` statement is
  refused.
- The value of the last expression comes back as `util.inspect` shows it, with the output of the
  code.
- Code that does not parse runs nothing.

### Bun

On Bun, `Bun.Transpiler` in `replMode` compiles the code, and `node:vm` runs it.

- A static `import` works, and `const` and `let` can be declared again.
- A declaration answers its value: `const n = 1` shows `1`.
- Error frames in the code show `REPL` without a line, because the lines are those of the
  compiled code.

### Timeouts

`timeout` sets how many seconds `js.repl_eval` waits for the answer (30 by default). After the
timeout the code is interrupted, and the REPL state stays:

- Synchronous code, such as a busy loop, stops at once.
- Code that waits on I/O fails at its next `fetch`, `node:http`, `node:https`, `pg` or `ioredis`
  call. I/O that other code started goes on.
- A promise that makes no I/O call is abandoned after 2 seconds, so that the REPL answers again.
  It can still run, but its next I/O call fails.

A long loop without I/O can call `checkpoint()` to stop there. Evaluating without a live REPL or an eligible auto-start reports an error, and so does code that does not stop.

## NestJS

`js.repl_start(nest="auto")` loads a built NestJS app into the REPL. Build the app first, for
example with `nest build`. The REPL runs the built JavaScript, because Nest's dependency injection
needs the metadata that the TypeScript compiler emits.

- `"auto"` reads `entryFile` and `sourceRoot` from `nest-cli.json` and takes the newer of
  `dist/<entry>.js` and `dist/<sourceRoot>/<entry>.js`. Pass a path, relative to `cwd`, to choose.
- `"auto"` reads only the top-level keys of `nest-cli.json`. For an app under `projects`, pass its
  built entry, for example `nest="dist/worker/main.js"`.
- The entry runs up to its `NestFactory` call. The REPL makes an application context from the
  same root module. The app does not listen.
- `init` is `False` by default, so no lifecycle hook runs: no queue, schedule or connection that
  `onModuleInit` starts. Run `await app.init()` later, or start with `init=True`.
- `detail` says when a source in `sourceRoot` is newer than the build.

The REPL binds these names:

| Name | Value |
| --- | --- |
| `get`, `$`, `resolve`, `select`, `debug`, `methods`, `help` | Nest's own REPL functions. |
| Each provider, controller and module class | The class, by its name. |
| `svc(name)` | The provider or controller instance with that class name. A request-scoped or transient provider is refused: use `await resolve(X)`. |
| `services(regex)` | The names of the providers and controllers. |
| `load(path)` | `require` of a path in the build output, or of a package. |
| `app` | The application context. |
| `checkpoint()` | Stops the eval here when it was interrupted. |

A name that is already a global of the runtime is not bound over, and `detail` lists it.

A `.vis/js-repl.cjs` file in `cwd` or a parent up to the repository root adds project code. It can
export `before({ require, dist, cwd })`, which runs before the app loads, and
`bindings({ app, require, dist, cwd })`, which returns more names to bind.

A live REPL that runs another app, or no app, is refused.
