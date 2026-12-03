(ns vis-lang-javascript.runtimes
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [vis-lang-interface.process :as process]))

(def runtimes
  {"node" {:name "node" :label "Node" :minimum [22 18 0] :minimum-text "22.18"
           :flags ["--disable-warning=ExperimentalWarning" "--input-type=module"]}
   "bun" {:name "bun" :label "Bun" :minimum [1 4 5] :minimum-text "1.4.5"
          :flags ["--no-env-file"]}})

(defn error! [message] (throw (ex-info message {})))

(defn read-object [path]
  (try (let [data (json/parse-string (slurp (str path) :encoding "UTF-8"))]
         (if (map? data) data {}))
       (catch Exception _ {})))

(defn ancestor-paths [dir] (take-while some? (iterate fs/parent (fs/absolutize dir))))

(defn- project-parents [dir]
  (loop [[dir & more] (ancestor-paths dir), found []]
    (let [found (conj found dir)]
      (if (or (not more) (fs/exists? (fs/path dir ".git"))) found (recur more found)))))

(defn- detected [dir]
  (or (some (fn [directory]
              (let [has? #(some (fn [f] (fs/exists? (fs/path directory f))) %)
                    manager (get (read-object (fs/path directory "package.json")) "packageManager")]
                (cond (has? ["bun.lock" "bun.lockb"]) "bun"
                      (and (string? manager) (seq manager))
                      (if (str/starts-with? manager "bun@") "bun" "node")
                      (has? ["package-lock.json" "npm-shrinkwrap.json"
                             "pnpm-lock.yaml" "yarn.lock"]) "node")))
            (project-parents dir))
      "node"))

(defn runtime-name [dir wanted]
  (case wanted
    "auto" (detected dir)
    ("node" "bun") wanted
    (error! (str "runtime must be one of auto, node, bun, not " (pr-str wanted)))))

(defn version [s]
  (some->> (re-matches #"v?(\d+)\.(\d+)\.(\d+)" (or s "")) rest (mapv parse-long)))

(defn- version-file [dir]
  (let [places (project-parents dir)
        find-file (fn [name] (some #(when (fs/regular-file? %) %) (map #(fs/path % name) places)))]
    (or (find-file ".nvmrc") (find-file ".node-version"))))

(defn- version-spec [path]
  (->> (str/split-lines (slurp (str path) :encoding "UTF-8"))
       (map #(str/trim (first (str/split % #"#" 2))))
       (remove str/blank?)
       (str/join " ")))

(defn- nvm-prefix [home spec]
  (loop [spec spec, seen #{}]
    (cond
      (re-matches #"v?\d+(?:\.\d+){0,2}" spec)
      (mapv parse-long (str/split (str/replace-first spec #"^v" "") #"\."))
      (#{"node" "stable"} spec) []
      (and (not (seen spec))
           (re-matches #"(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*|lts/(?:[A-Za-z0-9_-]+|\*))" spec))
      (when-let [target (try (version-spec (fs/path home "alias" spec)) (catch Exception _ nil))]
        (recur target (conj seen spec))))))

(defn- nvm-binary [home spec]
  (when-let [prefix (nvm-prefix home spec)]
    (let [installed (try (fs/list-dir (fs/path home "versions/node"))
                         (catch java.io.IOException _ []))]
      (->> installed
           (keep (fn [p]
                   (let [v (version (fs/file-name p)), binary (fs/path p "bin/node")]
                     (when (and v (= prefix (subvec v 0 (count prefix)))
                                (fs/regular-file? binary) (fs/executable? binary))
                       [v (str binary)]))))
           sort last second))))

(defn- nvm-home []
  (let [host-env (ns-resolve 'vis.extension 'host-env)]
    (fs/absolutize (fs/expand-home (or (when host-env (not-empty (host-env "NVM_DIR"))) "~/.nvm")))))

(defn hook-env []
  (if-let [api (ns-resolve 'vis.extension 'hook-env)] (or (api) {}) {}))

(defn- installation [name]
  (some-> (fs/which name) fs/real-path fs/parent fs/parent))

(defn tool-options
  "Grant toolchain reads from trusted host locations, not the project's PATH or .env."
  [dir]
  {:dir (str dir)
   :read-only (->> [(installation "node") (installation "bun") (fs/path (nvm-home) "versions/node")]
                   (filter #(and % (fs/parent %) (fs/directory? %)))
                   (map (comp str fs/real-path)) distinct vec)})

(defn- find-program [program]
  (some-> (fs/which program) fs/absolutize str))

(defn child-env [{:keys [name binary]} env]
  (if (= "node" name)
    (let [path (get env "PATH" (or (System/getenv "PATH") "/bin:/usr/bin"))]
      (assoc env "PATH" (str (fs/parent binary) (when (seq path) (str java.io.File/pathSeparator path)))))
    env))

(defn- select-node [dir]
  (let [home (nvm-home)]
    (if-let [pin (version-file dir)]
      (let [spec (try (version-spec pin)
                      (catch Exception e
                        (error! (str "Cannot read the Node version in " pin ": " (ex-message e)))))
            binary (or (nvm-binary home spec)
                       (error! (str pin " asks for Node '" (if (seq spec) spec "(empty)")
                                    "', but it is not installed in " home
                                    ". Check the version and run nvm install in the project.")))]
        [binary (fs/file-name pin)])
      (or (when-let [binary (find-program "node")] [binary "PATH"])
          (when-let [binary (nvm-binary home "default")] [binary "nvm default"])
          (error! (str "node is not on PATH and nvm has no installed default."
                       " Run nvm install or put Node on PATH."))))))

(defn choose [dir wanted]
  (let [{:keys [name minimum] :as chosen} (runtimes (runtime-name dir wanted))]
    (if (= name "node")
      (let [[binary source] (select-node dir)
            chosen (assoc chosen :binary binary :source source)
            checked (try (process/run [binary "--version"]
                                      (assoc (tool-options dir) :env (child-env chosen (hook-env)) :timeout-s 10))
                         (catch clojure.lang.ExceptionInfo e
                           (if (= :tool-timeout (:type (ex-data e)))
                             (error! (str binary " (" source ") did not answer --version."))
                             (throw e))))
            reported (str/trim (:out checked)), v (version reported)]
        (when-not (and (:is-ok checked) (str/starts-with? reported "v") v)
          (error! (str binary " (" source ") did not report a Node version.")))
        (when (neg? (compare v minimum))
          (error! (str "Node " reported " from " source " (" binary ") is too old."
                       " Use Node 22.18 or newer.")))
        (assoc chosen :version reported))
      (do (when-not (find-program "bun")
            (error! (str "bun is not on PATH, and "
                         (if (= wanted "auto") "the project uses Bun" "runtime='bun' was asked for") ".")))
          chosen))))
