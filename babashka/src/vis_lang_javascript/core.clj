(ns vis-lang-javascript.core
  "Test and REPL tools for JavaScript and TypeScript."
  (:require [vis-lang-javascript.repl :as repl]
            [vis-lang-javascript.runner :as runner]))

(defn run-tests [options] (runner/run-tests options))

(defn repl-start [options] (repl/repl-start options))

(defn repl-status [options] (repl/repl-status options))

(defn repl-stop [options] (repl/repl-stop options))

(defn repl-eval [code options] (repl/repl-eval code options))
