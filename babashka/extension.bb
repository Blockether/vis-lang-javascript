;; Generate vis-extension.json with Vis implementation/print-manifest!.
(ns vis-lang-javascript.extension
  (:require [vis-lang-javascript.core :as tools]))

(defn- run-tests
  "Run the project's own test runner: Vitest or Jest when package.json
declares it, else bun test on Bun or node:test on Node.

A declared runner wins over runtime. Jest and Vitest come from the
project's node_modules/.bin. Counts and failures come from the report
the runner writes: JSON for Jest and Vitest, JUnit for bun test and
node:test. A directory given to node:test runs its *.test.* and *.spec.*
files. node:test refuses a nonzero max_failures. Jest and Vitest refuse
runtime=\"bun\". Raises ToolMissing when the runner or runtime is not installed and
ToolTimeout when the run outlives timeout_s."
  [opts]
  (tools/run-tests opts))

(defn- repl-start
  "Start a persistent REPL for this directory, or keep the live one.

\"auto\" runs Bun when the project uses it (bun.lock, bun.lockb or
\"packageManager\": \"bun@...\"), else Node. It needs Node 22.18 or newer
from nvm or PATH, or Bun 1.4.5 or newer on PATH. A .nvmrc or .node-version
file selects an installed Node from nvm. require and import() resolve
from the directory.
A live REPL is never replaced, because its state is the work: \"auto\"
keeps it, and a live REPL on another named runtime is refused. It gets
the variables that a `before` op hook on `js.repl_start` adds with
`hooks.env`, over those of env_file; NODE_OPTIONS and BUN_OPTIONS
from the file are skipped. A live REPL with other variables is refused.

With nest, the REPL loads the built app (build it first) up to its
NestFactory call and makes an application context from that root
module. It does not listen, and without init no lifecycle hook runs.
Nest's REPL functions are bound (get, $, resolve, select, debug,
methods, help), every provider, controller and module class by name, and
svc(name), services(regex), load(path in dist), app and checkpoint().
svc refuses a request-scoped or transient provider: use await resolve(X).
A `.vis/js-repl.cjs` in cwd or a parent can export before(ctx) and
bindings(ctx). An interrupted eval fails at its next fetch, HTTP, pg or
ioredis call. Raises ToolMissing when the runtime is not installed or
is too old, and RuntimeError when it fails its startup handshake."
  [opts]
  (tools/repl-start opts))

(defn- repl-status
  "Whether this directory has a live REPL, its runtime, and whether it is busy."
  [opts]
  (tools/repl-status opts))

(defn- repl-stop
  "Stop this directory's REPL. Safe when none is running."
  [opts]
  (tools/repl-stop opts))

(defn- repl-eval
  "Evaluate code in the live REPL, keeping declarations between calls.

TypeScript types are stripped before the code runs. Node 26 and later
cannot transform enums, namespaces with runtime code, or parameter
properties. Use Node 24 or Bun, or compile the code first.
Top-level await works. Use require() or await import()
for modules; on Node a static import statement is refused. On Bun a
static import works, a const can be declared again, and a declaration
answers its value. The value of the last
expression comes back as util.inspect shows it, with what the code
printed. Code that does not parse runs nothing. A timeout interrupts
synchronous code, or abandons a promise that the code waits on; that
promise can still run. Start the REPL first: evaluating without one
raises ReplError, and so does code that does not stop."
  [code opts]
  (tools/repl-eval code opts))

{:vis/extension
 {:name "vis-lang-javascript"
  :version "0.3.1"
  :description "JavaScript and TypeScript tools on Node.js and Bun: test runs and a managed REPL."
  :category :tools
  :alias :js
  :prompts {:python "JavaScript and TypeScript (Node.js or Bun):
- Test -> js.run_tests (project runner, not shell).
- Start or reuse a REPL for this directory -> js.repl_start (NestJS: nest=\"auto\").
- Check for a live REPL -> js.repl_status (it persists between calls).
- Evaluate in that REPL -> js.repl_eval (require() or await import()).
- Stop the REPL -> js.repl_stop.
- Need arguments or options -> doc(tool)."
            :babashka "JavaScript and TypeScript (Node.js or Bun):
- Test with (js/run-tests {}). Use the project runner, not a shell command.
- Start or reuse a REPL with (js/repl-start {}). For NestJS, use (js/repl-start {:nest \"auto\"}).
- Check for a live REPL with (js/repl-status {}). The REPL keeps its state between calls.
- Evaluate with (js/repl-eval \"code\" {}). Use require() or await import().
- Stop with (js/repl-stop {})."}
  :env ["NVM_DIR"]
  :implementations {:python {:entry "extension.py"}}
  :tools [{:id :run_tests
           :fn #'run-tests
           :tag :verification
           :activity {:presenter :tests :label "Run JavaScript tests"}
           :parameters [{:name :paths
                         :type [:string :array]
                         :required false
                         :doc "Test files or directories; the runner discovers when empty."
                         :default []}
                        {:name :cwd
                         :type :string
                         :required false
                         :doc "Project directory; inferred from paths when empty."
                         :default ""}
                        {:name :keyword
                         :type :string
                         :required false
                         :doc "Run only the tests whose name matches."
                         :default ""}
                        {:name :max_failures
                         :type :integer
                         :required false
                         :doc "Set the failure limit for Bun, Jest or Vitest; 0 disables the limit."
                         :default 0}
                        {:name :timeout_s
                         :type :integer
                         :required false
                         :doc "Seconds before the run is abandoned."
                         :default 900}
                        {:name :runtime
                         :type :string
                         :required false
                         :doc "auto (Bun when the project uses it, else Node), node or bun."
                         :default "auto"}]
           :result {"$ref" "https://vis.blockether.com/schema/language-result.json#/$defs/test_result"}}
          {:id :repl_start
           :fn #'repl-start
           :tag :mutation
           :activity {:presenter :generic :label "Start JavaScript REPL"}
           :parameters [{:name :cwd
                         :type :string
                         :required false
                         :doc "Project directory to run the REPL in."
                         :default ""}
                        {:name :runtime
                         :type :string
                         :required false
                         :doc "auto (Bun when the project uses it, else Node), node or bun."
                         :default "auto"}
                        {:name :nest
                         :type :string
                         :required false
                         :doc "Built NestJS entry file to load the app from, relative to cwd, or auto for the one nest-cli.json names; empty for a plain REPL."
                         :default ""}
                        {:name :init
                         :type :boolean
                         :required false
                         :doc "Run the Nest app's init: lifecycle hooks, and with them its queues, schedules and connections."
                         :default false}
                        {:name :env_file
                         :type :string
                         :required false
                         :doc "Dotenv file, relative to cwd, whose variables the REPL gets."
                         :default ""}]
           :result {"$ref" "https://vis.blockether.com/schema/language-result.json#/$defs/repl_session"}}
          {:id :repl_status
           :fn #'repl-status
           :tag :observation
           :activity {:presenter :generic :label "Check JavaScript REPL" :show-start false}
           :parameters [{:name :cwd
                         :type :string
                         :required false
                         :doc "Project directory the REPL runs in."
                         :default ""}]
           :result {"$ref" "https://vis.blockether.com/schema/language-result.json#/$defs/repl_session"}}
          {:id :repl_stop
           :fn #'repl-stop
           :tag :mutation
           :activity {:presenter :generic :label "Stop JavaScript REPL" :show-start false}
           :parameters [{:name :cwd
                         :type :string
                         :required false
                         :doc "Project directory the REPL runs in."
                         :default ""}]
           :result {"$ref" "https://vis.blockether.com/schema/language-result.json#/$defs/repl_session"}}
          {:id :repl_eval
           :fn #'repl-eval
           :tag :mutation
           :activity {:presenter :repl :label "Evaluate in JavaScript REPL"}
           :parameters [{:name :code
                         :type :string
                         :required true
                         :doc "JavaScript or TypeScript source to evaluate."}
                        {:name :cwd
                         :type :string
                         :required false
                         :doc "Project directory the REPL runs in."
                         :default ""}
                        {:name :timeout_ms
                         :type :integer
                         :required false
                         :doc "Milliseconds to wait for the answer."
                         :default 30000}]
           :result {"$ref" "https://vis.blockether.com/schema/language-result.json#/$defs/repl_result"}}]}}
