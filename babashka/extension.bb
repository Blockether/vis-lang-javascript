(ns vis-lang-javascript.extension
  (:require [vis-lang-javascript.core :as tools]))

(defn- run-tests
  [opts]
  (tools/run-tests opts))

(defn- repl-start
  [opts]
  (tools/repl-start opts))

(defn- repl-status
  [opts]
  (tools/repl-status opts))

(defn- repl-stop
  [opts]
  (tools/repl-stop opts))

(defn- repl-eval
  [code opts]
  (tools/repl-eval code opts))
