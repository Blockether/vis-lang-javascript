(ns vis-lang-javascript.extension
  (:require [vis-lang-javascript.core :as tools]))

(def vis-prompt
  "JavaScript and TypeScript (Node.js or Bun):\n- Test with (js/run-tests {}). Use the project runner, not a shell command.\n- Start or reuse a REPL with (js/repl-start {}). For NestJS, use (js/repl-start {:nest \"auto\"}).\n- Check for a live REPL with (js/repl-status {}). The REPL keeps its state between calls.\n- Evaluate with (js/repl-eval \"code\" {}). Use require() or await import().\n- Stop with (js/repl-stop {}).")

(defn- ^:vis/async js--run-tests
  [opts]
  (future
    (tools/run-tests opts)))

(defn- ^:vis/async js--repl-start
  [opts]
  (future
    (tools/repl-start opts)))

(defn- ^:vis/async js--repl-status
  [opts]
  (future
    (tools/repl-status opts)))

(defn- ^:vis/async js--repl-stop
  [opts]
  (future
    (tools/repl-stop opts)))

(defn- ^:vis/async js--repl-eval
  [code opts]
  (future
    (tools/repl-eval code opts)))
