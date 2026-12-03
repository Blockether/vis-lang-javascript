(ns vis-lang-javascript.runner
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.data.xml :as xml]
            [clojure.string :as str]
            [vis-lang-interface.process :as process]
            [vis-lang-interface.project :as project]
            [vis-lang-interface.results :as results]
            [vis-lang-javascript.runtimes :as runtimes])
  (:import [java.nio.file Files LinkOption OpenOption]))

(def ^:private declared ["vitest" "jest"])

(def ^:private ansi #"\x1b\[[0-9;]*[A-Za-z]")

(defn- plain [text] (str/replace (or text "") ansi ""))

(defn- tail [text limit] (subs text (max 0 (- (count text) (long limit)))))

(defn- read-report [path]
  ;; The runner supplied this file. Do not follow a link out of its scratch area.
  (with-open [in (Files/newInputStream path (into-array OpenOption [LinkOption/NOFOLLOW_LINKS]))]
    (slurp in :encoding "UTF-8")))

(defn- select-runner [root runtime]
  (let [built-in (runtimes/runtime-name root runtime)
        manifest (runtimes/read-object (fs/path root "package.json"))
        deps (merge (get manifest "devDependencies") (get manifest "dependencies"))]
    (if-let [name (some #(when (contains? deps %) %) declared)]
      (if (= "bun" runtime)
        (runtimes/error! (str name " uses Node; runtime='bun' is not supported"))
        name)
      built-in)))

(defn- runner-binary [root name]
  (or (some #(when (fs/exists? %) (str %))
            (map #(fs/path % "node_modules/.bin" name) (runtimes/ancestor-paths root)))
      (runtimes/error! (str name " is declared in package.json but not installed; install the"
                            " project's dependencies, for example with npm install or pnpm install."))))

(defn- path-in [root path] (if (fs/absolute? path) (fs/path path) (fs/path root path)))

(defn- test-argv [name root paths report keyword max-failures runtime]
  (let [argv (case name
               "node" [(:binary runtime) "--test" "--test-reporter=spec"
                       "--test-reporter-destination=stdout" "--test-reporter=junit"
                       (str "--test-reporter-destination=" report)]
               "bun" ["bun" "test" "--reporter=junit" (str "--reporter-outfile=" report)]
               "jest" [(runner-binary root name) "--ci" "--json"
                       (str "--outputFile=" report) "--testLocationInResults"]
               "vitest" [(runner-binary root name) "run" "--reporter=default"
                         "--reporter=json" (str "--outputFile.json=" report)])
        paths (case name
                "node" (map #(if (fs/directory? (path-in root %))
                               (str (str/replace % #"/+$" "") "/**/*.{test,spec}.{js,mjs,cjs,ts,mts,cts}") %)
                            paths)
                "bun" (map #(if (or (fs/absolute? %) (str/starts-with? % ".")) % (str "./" %)) paths)
                paths)]
    (into (cond-> argv
            (pos? max-failures) (conj (str "--bail=" max-failures))
            (and (seq keyword) (= "node" name)) (conj (str "--test-name-pattern=" keyword))
            (and (seq keyword) (not= "node" name)) (conj "-t" keyword))
          paths)))

(defn- relative [root path]
  (if (str/blank? path)
    ""
    (try (let [p (fs/normalize (fs/absolutize path))
               p (if (fs/exists? p) (fs/real-path p) p)]
           (if (fs/starts-with? p root) (str (fs/relativize root p)) path))
         (catch Exception _ path))))

(defn- line-in [text path]
  (when (seq path)
    (let [file (java.util.regex.Pattern/quote (fs/file-name path))]
      (some-> (re-find (re-pattern (str file ":(\\d+):\\d+")) text) second parse-long))))

(defn- stack-location [text]
  (or (some (fn [[_ path line]] (when-not (str/includes? path "/node_modules/") [path (parse-long line)]))
            (re-seq #"(?:file://)?(/[^\s:()'\"]+):(\d+):\d+" text))
      ["" 0]))

(defn- failure [root test path line message]
  (results/test-failure {:test test :path (relative root path) :line line :message message}))

(defn- unloaded [root output]
  (mapv (fn [[_ file message]]
          (failure root (fs/file-name file) (str (path-in root file)) 0 (str/trim message)))
        (re-seq #"(?ms)^(?:::group::)?(\S[^\n]*):\n\n# Unhandled error between tests\n-+\n(.*?)\n-+$"
                output)))

(defn- test-cases [node titles]
  (mapcat (fn [{:keys [tag attrs content] :as child}]
            (case tag
              :testsuite (let [title (get attrs :name "")]
                           (test-cases child (cond-> titles (not= title (:file attrs)) (conj title))))
              :testcase [[attrs (group-by :tag (filter map? content)) titles]]
              []))
          (filter map? (:content node))))

(defn junit-result [text root output duration extra]
  (let [cases (test-cases (xml/parse-str text :support-dtd false :supporting-external-entities false) [])
        counts (reduce (fn [m [attrs children titles]]
                         (let [problem (or (first (:failure children)) (first (:error children)))]
                           (cond
                             (:skipped children) (update m :skipped inc)
                             problem (let [body (str/trim (plain (apply str (take-while string? (:content problem)))))
                                           reason (str/trim (plain (get-in problem [:attrs :message])))
                                           reason (if (seq reason) reason (first (str/split body #"\n" 2)))
                                           file (:file attrs)
                                           [file line] (if (seq file)
                                                         [file (or (line-in body file)
                                                                   (some-> (:line attrs) parse-long) 0)]
                                                         (stack-location body))]
                                       (-> m (update :failed inc)
                                           (update :failures conj
                                                   (failure root (str/join " › " (conj titles (get attrs :name "")))
                                                            file line (str reason (when (and (seq body) (not= body reason))
                                                                                    (str "\n" body)))))))
                             :else (update m :passed inc))))
                       {:passed 0 :failed 0 :skipped 0 :failures []} cases)]
    (results/test-result (-> counts
                             (assoc :language "javascript" :total (+ (count cases) (count extra))
                                    :output output :duration-ms duration)
                             (update :failed + (count extra))
                             (update :failures into extra)))))

(defn json-result [report root output duration]
  (let [suites (for [suite (get report "testResults")
                     :let [path (get suite "name" "")
                           message (str/trim (plain (get suite "message")))
                           cases (filter #(= "failed" (get % "status")) (get suite "assertionResults"))
                           broken? (and (= "failed" (get suite "status")) (seq message) (empty? cases))]]
                 (if broken?
                   {:broken 1 :failures [(failure root (fs/file-name path) path (or (line-in message path) 0) message)]}
                   {:broken 0
                    :failures (mapv (fn [row]
                                      (let [text (str/trim (plain (str/join "\n" (get row "failureMessages"))))
                                            line (get-in row ["location" "line"])]
                                        (failure root (str/join " › " (conj (vec (get row "ancestorTitles"))
                                                                            (get row "title" "")))
                                                 path (or (when (and line (not= 0 line)) line)
                                                          (line-in text path) 0) text)))
                                    cases)}))
        broken (reduce + (map :broken suites))
        n #(long (or (get report %) 0))]
    (results/test-result {:language "javascript" :duration-ms duration :output output
                          :total (+ (n "numTotalTests") broken) :passed (n "numPassedTests")
                          :failed (+ (n "numFailedTests") broken)
                          :skipped (+ (n "numPendingTests") (n "numTodoTests"))
                          :failures (into [] (mapcat :failures) suites)})))

(defn run-tests [{:keys [paths cwd keyword max-failures timeout-s runtime]
                  :or {cwd "" keyword "" max-failures 0 timeout-s 900 runtime "auto"}}]
  (when-not (and (integer? max-failures) (not (neg? (long max-failures))))
    (runtimes/error! "max_failures must be a nonnegative integer"))
  (let [paths (project/string-list paths)
        root (project/project-root (or (not-empty cwd) (first paths) ".") ["package.json" ".git"])
        name (select-runner root runtime)]
    (when (and (= "node" name) (pos? max-failures))
      (runtimes/error! "node:test does not support max_failures; use 0"))
    (let [work (process/run-directory "javascript-tests")
          junit? (not (some #{name} declared))
          report (fs/path work (if junit? "report.xml" "report.json"))]
      (try
        (let [built-in (when junit? (runtimes/choose root name))
              argv (test-argv name root paths report keyword max-failures built-in)
              selected (or built-in (runtimes/choose root "node"))
              env (when (= "node" (:name selected)) (runtimes/child-env selected (runtimes/hook-env)))
              ran (process/run argv (assoc (runtimes/tool-options root) :env env :timeout-s timeout-s :read-write [work]))
              printed (plain (str (:out ran) (:err ran)))
              output (tail printed 20000)
              duration (:duration-ms ran)
              extra (when (= "bun" name) (unloaded root printed))]
          (cond
            (and (not (fs/regular-file? report)) (seq extra)) (junit-result "<testsuites/>" root output duration extra)
            (not (fs/regular-file? report))
            (results/test-result {:language "javascript" :total 0 :passed 0 :failed 1 :skipped 0
                                  :duration-ms duration :output output
                                  :failures [(failure root (str name " run") "" 0
                                                      (str name " exited with status " (:exit-code ran)
                                                           " and wrote no report.\n" (tail output 4000)))]})
            :else (let [report (read-report report)]
                    (if junit? (junit-result report root output duration extra)
                        (json-result (json/parse-string report) root output duration)))))
        (finally (fs/delete-tree work))))))
