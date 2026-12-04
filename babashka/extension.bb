(ns vis-lang-javascript.extension
  (:require [vis-lang-javascript.core :as tools]))

(def vis-prompt
  "JavaScript and TypeScript (Node.js or Bun):\n- Test with (js/run-tests {}). Use the project runner, not a shell command.\n- Start or reuse a REPL with (js/repl-start {}). For NestJS, use (js/repl-start {:nest \"auto\"}).\n- Check for a live REPL with (js/repl-status {}). The REPL keeps its state between calls.\n- Evaluate with (js/repl-eval \"code\" {}). Use require() or await import().\n- Stop with (js/repl-stop {}).")

(defn- js--run-tests
  [opts]
  (tools/run-tests opts))

(defn- js--repl-start
  [opts]
  (tools/repl-start opts))

(defn- js--repl-status
  [opts]
  (tools/repl-status opts))

(defn- js--repl-stop
  [opts]
  (tools/repl-stop opts))

(defn- js--repl-eval
  [code opts]
  (tools/repl-eval code opts))
