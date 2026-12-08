(ns vis-lang-javascript.repl
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [vis-lang-interface.host :as host]
            [vis-lang-interface.process :as process]
            [vis-lang-interface.project :as project]
            [vis-lang-interface.results :as results]
            [vis-lang-javascript.profile :as profile]
            [vis-lang-javascript.runtimes :as runtimes])
  (:import [java.security MessageDigest]
           [java.util UUID]))

(def ^:private loader
  (str "const { pathToFileURL } = await import('node:url');"
       " await import(pathToFileURL(process.env.VIS_LANG_RENDEZVOUS + '/driver.mjs').href);"))

(def ^:private source-names ["driver.mjs" "core.mjs" "resolve.mjs" "cancel.cjs" "nest.cjs"])

(def ^:private unavailable
  "The live REPL files are unavailable. Call (js/repl-stop {}) to end it.")

(def ^:private busy "The REPL is busy: code from an earlier eval still runs in it.")

(def ^:private conversation (Object.))

(defn- resource-text [name] (slurp (io/resource (str "vis_lang_javascript/" name)) :encoding "UTF-8"))

(defn- digest [value]
  (apply str (map #(format "%02x" (bit-and 255 (long %)))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes (str value) "UTF-8")))))

(defn- canonical [path]
  (if (fs/exists? path)
    (fs/real-path path)
    (if-let [parent (fs/parent path)]
      (fs/normalize (fs/path (canonical parent) (fs/file-name path)))
      (fs/normalize path))))

(defn- abbreviate [path]
  (let [p (str path), home (System/getProperty "user.home")]
    (if (str/starts-with? p home) (str "~" (subs p (count home))) p)))

(defn- write-json! [file value]
  (spit (str file) (json/generate-string value) :encoding "UTF-8"))

(defn- location [cwd]
  (let [cwd (str (canonical (project/absolute-path (or (not-empty cwd) "."))))
        id (str "vis-lang-javascript-" (subs (digest cwd) 0 12))
        session (:session-id ((host/api 'caller)))
        state (fs/path ((host/api 'state-dir)) "repl" (digest session) id)]
    {:cwd cwd :id id :state state :place (fs/path state "io")}))

(defn- argv [{:keys [runtime binary]} code]
  (into [(or (not-empty binary) runtime)] (concat (get-in runtimes/runtimes [runtime :flags]) ["-e" code])))

(defn- launch-line [{:keys [place] :as repl}]
  ;; Both holders belong to the kept process. A worker can leave and return
  ;; without closing the JS process's stdin or waiting for it to open a FIFO.
  (let [q #(process/shell-word (fs/path place %))]
    (str "exec " (process/shell-command (argv repl loader))
         " 3<>" (q "requests") " 4<>" (q "answers") " <&3 >&4")))

(defn- launch-fields [location command]
  ;; The launch line is an ownership marker even if metadata and FIFOs are gone.
  (when-let [[_ encoded] (re-find #"^exec ('(?:[^']|'\x22'\x22')*') " (or command ""))]
    (let [binary (str/replace (subs encoded 1 (dec (count encoded))) "'\"'\"'" "'")
          runtime (str (fs/file-name binary))
          repl (assoc location :runtime runtime :binary binary)]
      (when (and (runtimes/runtimes runtime) (= (launch-line repl) command))
        repl))))

(defn- live [{:keys [cwd id state place] :as location}]
  (when-let [shell ((host/api 'shell-attach) id)]
    (if-let [owned (when (= cwd (:cwd shell)) (launch-fields location (:command shell)))]
      (let [metadata (runtimes/read-object (fs/path state "metadata.json"))
            fields (select-keys (update-keys metadata keyword) [:source :version :env :profile :setup])]
        (assoc (merge owned fields)
               :unavailable? (or (empty? metadata)
                                 (not (every? #(fs/exists? (fs/path place %))
                                              ["driver.mjs" "requests" "answers" "interrupt"])))))
      (runtimes/error! "Cannot recognize the live REPL command. It was not stopped."))))

(defn- exchange [{:keys [place cwd id] :as repl} payload seconds]
  (let [request-id (str (UUID/randomUUID))
        args (into (argv repl (resource-text "exchange.mjs")) ["--" (str place) request-id])
        response (process/run args (assoc (runtimes/tool-options cwd) :read-write [place] :timeout-s seconds
                                          :stdin (str (json/generate-string (assoc payload :id request-id)) "\n")))]
    (if (:is-ok response)
      (json/parse-string (:out response) true)
      (if ((host/api 'shell-attach) id)
        (runtimes/error! (str "Cannot exchange messages with the REPL. " (str/trim (:err response))))
        (runtimes/error! "The REPL closed the connection; start it again with (js/repl-start {}).")))))

(defn- ping [repl seconds]
  (try (exchange repl {:op "ping"} seconds)
       (catch clojure.lang.ExceptionInfo e
         (when-not (= :tool-timeout (:type (ex-data e))) (throw e)))))

(defn- interrupt! [{:keys [place cwd] :as repl}]
  (try (:is-ok (process/run (into (argv repl (resource-text "exchange.mjs")) ["--" (str place) "" "interrupt"])
                            (assoc (runtimes/tool-options cwd) :read-write [place] :timeout-s 1)))
       (catch Exception _ false)))

(defn- settles [repl]
  (let [deadline (+ (System/nanoTime) 5000000000)]
    (loop []
      (let [left (/ (- deadline (System/nanoTime)) 1.0e9)]
        (when (pos? left)
          (let [pong (ping repl (min 1 left))]
            (if (:pong pong) pong (do (Thread/sleep 50) (recur)))))))))

(def ^:private interrupted
  {"io" (str "The code was interrupted at its next I/O call, which failed. The REPL"
             " answers again, and the changes the code made before it stopped stay. A"
             " request it had already sent may have run.")
   "abandoned" (str "The code was interrupted. The REPL answers again, and the changes"
                    " the code made before it stopped stay. The promise it waited on was abandoned:"
                    " it made no I/O call since the interrupt and can still run, but its next"
                    " fetch, HTTP, pg or ioredis call fails.")
   "" (str "The code was interrupted. The REPL answers again, and the changes the"
           " code made before it stopped stay. A promise that it started can still run.")})

(defn- timeout! [{:keys [runtime] :as repl} millis]
  (let [said (str (get-in runtimes/runtimes [runtime :label]) " eval timed out after " millis "ms")]
    (if-let [pong (and (interrupt! repl) (settles repl))]
      (runtimes/error! (str said ". " (get interrupted (:interrupted pong) (interrupted ""))))
      (runtimes/error! (str said ", and the code did not stop on the interrupt. The REPL is busy"
                            " until the code ends. Call (js/repl-stop {}) to end it, and lose its state.")))))

(defn- node-notes [{:keys [runtime binary version cwd]}]
  (when (= "node" runtime)
    (try (let [wanted (runtimes/choose cwd "node")]
           (when (or (not= (canonical (fs/path binary)) (canonical (fs/path (:binary wanted))))
                     (not= version (:version wanted)))
             [(str "Keeping the live REPL. A new REPL would use Node " (:version wanted)
                   " from " (:source wanted) " (" (:binary wanted) ").")]))
         (catch Exception e [(str "Keeping the live REPL. " (ex-message e))]))))

(defn- session [{:keys [cwd runtime version source setup] :as repl} running? event notes]
  (results/repl-session
   {:language "javascript" :id (abbreviate cwd) :directory cwd
    :command (if running?
               (let [[program & _ :as args] (argv repl loader)]
                 (conj (vec (drop-last 2 args)) (str "<vis " (fs/file-name program) " driver>")))
               [])
    :is-running running?
    :detail (str/join " · " (remove str/blank?
                                    (concat [event]
                                            (when running?
                                              [(str/join " " (remove str/blank? [(get-in runtimes/runtimes [runtime :label]) version]))
                                               source])
                                            (when (and running? (= "nest" (get setup "kind")))
                                              [(str "Nest " (get setup "module") (when (get setup "init") " initialized")
                                                    ", " (get setup "bound") " names bound")
                                               (when (seq (get setup "skipped"))
                                                 (str "not bound over globals: " (str/join ", " (get setup "skipped"))))])
                                            notes)))}))

(defn- profile-label [p]
  (if (= "nest" (get p "kind"))
    (str "with the Nest app of " (abbreviate (get p "entry")))
    "without a profile"))

(defn- keep! [{:keys [cwd runtime env profile] :as repl} wanted settings]
  (let [dir (abbreviate cwd)
        label #(get-in runtimes/runtimes [% :label] %)
        differing (sort (filter #(not= (env %) ((:fingerprint settings) %))
                                (into (set (keys env)) (keys (:fingerprint settings)))))
        asked (update-keys (:profile settings) name)]
    (cond
      (not (contains? #{"auto" "node" "bun"} wanted))
      (runtimes/runtime-name cwd wanted)
      (and (not= "auto" wanted) (not= runtime wanted))
      (runtimes/error! (str "The REPL for " dir " already runs on " (label runtime)
                            ". Call (js/repl-stop {}), then start it on " (label wanted) "."))
      (not= profile asked)
      (runtimes/error! (str "The REPL for " dir " already runs " (profile-label profile)
                            ". Call (js/repl-stop {}), then start it " (profile-label asked) "."))
      (seq differing)
      (runtimes/error! (str "The " (label runtime) " REPL for " dir " already runs with a different env ("
                            (str/join ", " differing) "). Call (js/repl-stop {}), then start it with this env.")))
    (session repl true "already running" (concat (node-notes repl) (:notes settings)))))

(defn- start! [{:keys [id cwd state place] :as location} wanted {:keys [profile env fingerprint notes]}]
  (let [{:keys [name label minimum minimum-text binary source] :as chosen} (runtimes/choose cwd wanted)
        repl (assoc location :runtime name :binary (or binary "") :source (or source ""))
        env (runtimes/child-env chosen (assoc env "VIS_LANG_IDLE_S" "900"
                                              "VIS_LANG_RENDEZVOUS" (str place)))
        api (host/api 'shell-cancel!)]
    (fs/delete-tree state)
    (fs/create-dirs place {:posix-file-permissions "rwx------"})
    (try
      (doseq [file source-names]
        (spit (str (fs/path place file)) (resource-text file) :encoding "UTF-8"))
      (write-json! (fs/path place "profile.json") profile)
      (let [dirs (assoc (runtimes/tool-options cwd) :read-write [place])
            fifo (process/run (into ["mkfifo" "-m" "600"]
                                    (map #(str (fs/path place %)) ["requests" "answers" "interrupt"])) dirs)]
        (when-not (:is-ok fifo) (runtimes/error! "Cannot make the Vis language runtime FIFOs."))
        (let [shell (process/shell! (launch-line repl) (assoc dirs :shell-id id :timeout-secs 0 :env env))]
          (when-not (and (process/shell-running? shell) (= (launch-line repl) (:command shell)))
            (runtimes/error! "Cannot start the managed REPL shell."))))
      (let [pong (exchange repl {:op "ping"} 20)
            version (:version pong)
            parts (runtimes/version version)]
        (when-not (= name (:runtime pong))
          (runtimes/error! (str "`" (or binary name) "` runs " (or (:runtime pong) "an unknown runtime"))))
        (when-not (and parts (not (neg? (compare parts minimum))))
          (runtimes/error! (str label " " version " is too old: the REPL needs " label " " minimum-text " or newer")))
        (let [setup (when (seq profile)
                      (let [answer (exchange repl {:op "setup"} 120)]
                        (when-not (:ok answer) (runtimes/error! (str "the Nest app did not start: " (:exc answer))))
                        (update-keys (dissoc answer :ok :id) clojure.core/name)))
              version (if (= name "node") (str "v" (str/replace-first version #"^v" "")) version)
              meta (assoc (select-keys repl [:runtime :binary :source])
                          :env fingerprint :profile profile :setup setup :version version)]
          (write-json! (fs/path state "metadata.json") meta)
          (session (merge repl meta) true "started" notes)))
      (catch Exception e
        (let [logs (try (some-> (process/shell-wait id 0) :out str/split-lines (->> (take-last 40)))
                        (catch Exception _ nil))]
          (try (api id) (catch Exception _))
          (fs/delete-tree state)
          (runtimes/error! (str label " REPL failed its startup handshake: " (ex-message e)
                                (when (seq logs) (str "\n" (str/join "\n" logs))))))))))

(defn repl-start [{:keys [cwd runtime] :or {runtime "auto"} :as options}]
  (locking conversation
    (let [location (location cwd)
          ;; dotenv and profile paths are relative to the requested directory.
          settings (profile/settings-for (:cwd location) options)
          settings (assoc settings :fingerprint (update-vals (:env settings) #(if (nil? %) "unset" (subs (digest %) 0 12))))]
      (if-let [repl (live location)]
        (if (:unavailable? repl)
          ;; Its files are gone, so it cannot be reached: end it and start anew.
          (do (process/shell-cancel! (:id location))
              (start! location runtime settings))
          (keep! repl runtime settings))
        (start! location runtime settings)))))

(defn repl-status [{:keys [cwd]}]
  (locking conversation
    (let [location (location cwd)]
      (if-let [repl (live location)]
        ;; Pinging from Babashka needs a new Node/Bun process. Status only observes.
        (session repl true "running" (when (:unavailable? repl) [unavailable]))
        (session location false "not running" [])))))

(defn repl-stop [{:keys [cwd]}]
  (locking conversation
    (let [{:keys [id state] :as location} (location cwd)
          repl (live location)]
      (when repl (process/shell-cancel! id))
      (fs/delete-tree state)
      (session location false (if repl "stopped" "not managed") []))))

(defn repl-eval [code {:keys [cwd timeout-ms] :or {timeout-ms 30000}}]
  (locking conversation
    (let [location (location cwd)
          repl (or (live location)
                   (runtimes/error! (str "No REPL is up for " (abbreviate (:cwd location))
                                         "; call (js/repl-start {:cwd " (pr-str (abbreviate (:cwd location)))
                                         "}) first")))
          millis (if (zero? timeout-ms) 30000 timeout-ms)]
      (when (:unavailable? repl) (runtimes/error! unavailable))
      (when-not (:pong (ping repl 1))
        (runtimes/error! (str busy " The code was not sent. Call (js/repl-stop {}) to end it.")))
      (let [started (System/nanoTime)
            answer (try (exchange repl {:code code} (/ millis 1000.0))
                        (catch clojure.lang.ExceptionInfo e
                          (if (= :tool-timeout (:type (ex-data e))) (timeout! repl millis) (throw e))))
            error (if (seq (:syntax answer)) (str (:syntax answer) "\nThe code was not evaluated.") (:exc answer))]
        (results/repl-result {:language "javascript" :id (abbreviate (:cwd repl))
                              :value (or (:value answer) "") :output (or (:out answer) "")
                              :error (or error "") :duration-ms (Math/round (/ (- (System/nanoTime) started) 1.0e6))
                              :is-running true :code (str/trimr code)})))))
