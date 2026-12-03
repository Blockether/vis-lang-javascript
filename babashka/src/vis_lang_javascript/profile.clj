(ns vis-lang-javascript.profile
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [vis-lang-javascript.runtimes :as runtimes]))

(defn- path-in [cwd path]
  (fs/normalize (if (fs/absolute? path) (fs/path path) (fs/path cwd path))))

(defn- value-of [raw]
  (let [raw (str/trim raw)
        q (first raw)
        end (when (#{\' \"} q) (str/index-of raw q 1))]
    (if end
      (let [text (subs raw 1 end)] (if (= \" q) (str/replace text "\\n" "\n") text))
      (str/trim (first (str/split raw #"\s+#" 2))))))

(defn- dotenv [cwd env-file]
  (if (seq env-file)
    (reduce (fn [acc line]
              (if-let [[_ name raw] (re-matches #"(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)"
                                                (str/trim line))]
                (if (#{"NODE_OPTIONS" "BUN_OPTIONS"} name)
                  (update acc :notes conj (str name " from " env-file " skipped"))
                  (assoc-in acc [:env name] (value-of raw)))
                acc))
            {:env {} :notes []}
            (str/split-lines (slurp (str (path-in cwd env-file)) :encoding "UTF-8")))
    {:env {} :notes []}))

(defn- nest-entry [cwd wanted]
  (let [config (runtimes/read-object (fs/path cwd "nest-cli.json"))
        entry-file (or (not-empty (get config "entryFile")) "main")
        source-root (or (not-empty (get config "sourceRoot")) "src")
        candidates [(fs/path "dist" (str entry-file ".js"))
                    (fs/path "dist" source-root (str entry-file ".js"))]
        installed (if (= "auto" wanted)
                    (or (->> candidates (map #(fs/path cwd %)) (filter fs/regular-file?)
                             (sort-by fs/last-modified-time #(compare %2 %1)) first)
                        (runtimes/error! (str "No built Nest entry in " cwd " (tried "
                                              (str/join ", " candidates) "). Build the app first,"
                                              " for example with `nest build`, or name the entry file.")))
                    (let [path (path-in cwd wanted)]
                      (if (fs/regular-file? path) path
                          (runtimes/error! (str path " does not exist. Build the app first,"
                                                " for example with `nest build`.")))))
        built (fs/last-modified-time installed)
        sources (path-in cwd source-root)
        stale? (and (fs/directory? sources)
                    (some #(pos? (compare (fs/last-modified-time %) built))
                          (fs/glob sources "**.ts")))]
    [(str (fs/real-path installed)) stale?]))

(defn settings-for [cwd {:keys [nest init env-file]}]
  (let [{:keys [env notes]} (dotenv cwd env-file)
        [entry stale?] (when (seq nest) (nest-entry cwd nest))]
    {:env (merge env (runtimes/hook-env))
     :profile (if entry {:kind "nest" :entry entry :init (boolean init)} {})
     :notes (cond-> notes stale?
                    (conj "the build is older than its sources: rebuild for the newest code"))}))
