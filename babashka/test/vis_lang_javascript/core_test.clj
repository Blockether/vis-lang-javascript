(ns vis-lang-javascript.core-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is run-tests]]
            [vis-lang-javascript.core :as js]
            [vis-lang-javascript.host :as host]))

(deftest node-tests
  (host/with-workspace
    (fn [{:keys [cwd calls]}]
      (spit (fs/file cwd "package.json") "{}")
      (fs/create-dirs (fs/path cwd "spec"))
      (spit (fs/file cwd "spec/math.test.mjs")
            (str "import { describe, it } from 'node:test';\nimport assert from 'node:assert';\n"
                 "describe('math', () => {\n  it('passes', () => {});\n  it('fails', () => assert.equal(2, 3));\n"
                 "  it.skip('later', () => {});\n});\n"))
      (let [result (js/run-tests {:paths "spec"})]
        (is (= [3 1 1 1 false] ((juxt :total :passed :failed :skipped :is-passed) result)))
        (is (= ["math › fails" "spec/math.test.mjs" 5]
               ((juxt :test :path :line) (first (:failures result)))))
        (is (some #(and (re-find #"reporter-destination=" (:command %)) (seq (:read-write %)))
                  (:launch @calls))))
      (is (= 1 (:passed (js/run-tests {:cwd cwd :keyword "passes"}))))
      (is (thrown-with-msg? Exception #"does not support max_failures"
                            (js/run-tests {:max-failures 1})))
      (is (thrown-with-msg? Exception #"nonnegative integer"
                            (js/run-tests {:max-failures -1})))
      (is (thrown-with-msg? Exception #"runtime must be one of"
                            (js/run-tests {:runtime "ruby"}))))))

(deftest kept-repl
  (host/with-workspace
    (fn [{:keys [cwd calls]}]
      (is (= "not running" (:detail (js/repl-status {}))))
      (is (= "not managed" (:detail (js/repl-stop {}))))
      (is (thrown-with-msg? Exception #"No REPL is up" (js/repl-eval "1" {})))
      (is (thrown-with-msg? Exception #"No built Nest entry" (js/repl-start {:nest "auto"})))
      (spit (fs/file cwd "dev.env") "TUNE=light\nNODE_OPTIONS='--bad-option'\n")
      (swap! calls assoc :hook-env {"TUNE" "hook value"})
      (let [start (js/repl-start {:env-file "dev.env"})]
        (is (:is-running start))
        (is (re-find #"started · Node v[0-9.]+ · PATH · NODE_OPTIONS from dev.env skipped" (:detail start))))
      (is (re-find #"^running · Node" (:detail (js/repl-status {:cwd cwd}))))
      (is (= "'hook value'" (:value (js/repl-eval "process.env.TUNE" {}))))
      (is (:is-running (js/repl-eval "const n: number = 4" {})))
      ;; Drop the tool namespace and reload it; the SDK still owns the live shell.
      (require 'vis-lang-javascript.repl :reload)
      (is (re-find #"^already running" (:detail (js/repl-start {:env-file "dev.env"}))))
      (is (thrown-with-msg? Exception #"already runs on Node" (js/repl-start {:runtime "bun"})))
      (swap! calls dissoc :hook-env)
      (is (thrown-with-msg? Exception #"different env \(TUNE\)" (js/repl-start {})))
      (let [answer (js/repl-eval "console.log('hello'); n + 2  " {})]
        (is (= ["6" "hello\n" ""] ((juxt :value :output :error) answer)))
        (is (= "console.log('hello'); n + 2" (:code answer))))
      (is (re-find #"The code was not evaluated" (:error (js/repl-eval "const invalid =" {}))))
      (is (thrown-with-msg? Exception #"timed out.*The code was interrupted"
                            (js/repl-eval "for (;;) {}" {:timeout-ms 300})))
      (is (= "4" (:value (js/repl-eval "n" {}))))
      (is (= "stopped" (:detail (js/repl-stop {}))))
      (is (false? (:is-running (js/repl-status {})))))))

(deftest stop-refuses-a-non-extension-command
  (host/with-workspace
    (fn [_]
      ;; Refuse shells with an unexpected command, even when the SDK owns them.
      (let [attach (ns-resolve 'vis.extension 'shell-attach)]
        (with-redefs-fn {attach (constantly {:status :running :command "sleep 30"})}
          #(do (is (thrown-with-msg? Exception #"live REPL command" (js/repl-stop {})))
               (is (thrown-with-msg? Exception #"live REPL command" (js/repl-status {})))))))))

(deftest bun-tests-and-repl
  (when (fs/which "bun")
    (host/with-workspace
      (fn [{:keys [cwd]}]
        (spit (fs/file cwd "bun.lock") "{}")
        (spit (fs/file cwd "value.test.ts")
              "import { test, expect } from 'bun:test'; test('value', () => expect(2).toBe(2));")
        (is (= 1 (:passed (js/run-tests {:paths ["value.test.ts"] :max-failures 1}))))
        (is (re-find #"started · Bun" (:detail (js/repl-start {}))))
        (is (= "2" (:value (js/repl-eval "const v: number = 2" {}))))
        (is (false? (:is-running (js/repl-stop {}))))))))

(deftest declared-runners
  (doseq [[name expected] [["vitest" "--outputFile.json"] ["jest" "--outputFile"]]]
    (host/with-workspace
      (fn [{:keys [cwd calls]}]
        (spit (fs/file cwd "package.json") (str "{\"devDependencies\":{\"" name "\":\"1\"}}"))
        (is (thrown-with-msg? Exception #"uses Node" (js/run-tests {:runtime "bun"})))
        (is (thrown-with-msg? Exception #"declared in package.json but not installed" (js/run-tests {})))
        (fs/create-dirs (fs/path cwd "node_modules/.bin"))
        (let [binary (fs/path cwd "node_modules/.bin" name)]
          (spit (str binary)
                (str "#!/bin/sh\nfor flag; do\n case \"$flag\" in\n"
                     "  " expected "=*) printf '%s' '{\"numTotalTests\":1,\"numPassedTests\":1}' > \"${flag#*=}\";;\n"
                     " esac\ndone\n"))
          (fs/set-posix-file-permissions binary "rwx------")
          (is (= 1 (:passed (js/run-tests {:keyword "sample" :max-failures 1}))))
          (is (some #(re-find #"'--bail=1' '-t' 'sample'" (:command %)) (:launch @calls))))))))

(deftest nvm-version-pin
  (host/with-workspace
    (fn [{:keys [cwd calls]}]
      (let [home (fs/create-dirs (fs/path cwd "nvm"))
            bin (fs/create-dirs (fs/path home "versions/node/v24.1.0/bin"))
            node (fs/path bin "node")]
        (swap! calls assoc "NVM_DIR" (str home))
        (spit (fs/file cwd ".node-version") "24 # project pin\n")
        (is (thrown-with-msg? Exception #"asks for Node '24'.*not installed" (js/repl-start {})))
        (spit (str node) "#!/bin/sh\nprintf 'v21.0.0\\n'\n")
        (fs/set-posix-file-permissions node "rwx------")
        (is (thrown-with-msg? Exception #"Node v21.0.0 from .node-version.*is too old" (js/repl-start {})))
        (is (some #(some #{(str (fs/real-path (fs/path home "versions/node")))} (:read-only %))
                  (:launch @calls)))))))

(deftest nest-repl
  ;; Build the shared fixture with npm and tsc before this test.
  (let [app (fs/absolutize "../tests/fixtures/nest-app")]
    (when (fs/regular-file? (fs/path app "dist/main.js"))
      (host/with-workspace
        (fn [_]
          (let [options {:cwd (str app)}
                start (js/repl-start (assoc options :nest "auto"))]
            (is (re-find #"Nest AppModule, [0-9]+ names bound" (:detail start)))
            (is (= "'Hello, REPL!'" (:value (js/repl-eval "svc('GreeterService').greet('REPL')" options))))
            (is (thrown-with-msg? Exception #"already runs with the Nest app"
                                  (js/repl-start options)))
            (is (false? (:is-running (js/repl-stop options))))))))))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'vis-lang-javascript.core-test)]
    (when (pos? (+ (long fail) (long error))) (System/exit 1))))
