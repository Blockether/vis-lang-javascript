(ns vis-lang-javascript.host
  "A local SDK stub. Only the test suite uses real unjailed processes."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [vis.extension :as vis])
  (:import [java.util UUID]
           [java.util.concurrent TimeUnit]))

(defn- snapshot [{:keys [id child command cwd]} seconds]
  (let [^Process p (:proc child)
        done (.waitFor p (long (* (double seconds) 1000)) TimeUnit/MILLISECONDS)]
    {"id" id "command" command "cwd" cwd "pid" (.pid p)
     "status" (if done "exited" "running")
     "out" (if done (str (:out @child) (:err @child)) "")
     "exit" (when done (.exitValue p))}))

(defn with-workspace [f]
  (let [root (fs/create-temp-dir {:prefix "vis-lang-js-test-"})
        dir #(str (fs/create-dirs (fs/path root %)))
        workspace (dir "workspace"), state (dir "state"), scratch (dir "scratch")
        calls (atom {}), children (atom {})
        stop (fn [id] (when-let [{:keys [child]} (get @children id)]
                        (when (.isAlive (:proc child)) (proc/destroy-tree child))
                        (.waitFor (:proc child) 5 TimeUnit/SECONDS)))
        start (fn [[command {:keys [cwd env shell-id timeout-secs read-write read-only]}]]
                (let [id (or shell-id (str (UUID/randomUUID)))
                      child (proc/process ["/bin/sh" "-c" command] {:dir cwd :extra-env env
                                                                    :out :string :err :string})
                      row {:id id :child child :command command :cwd cwd}]
                  (swap! children assoc id row)
                  (swap! calls update :launch (fnil conj []) {:command command :read-write read-write :read-only read-only})
                  (snapshot row timeout-secs)))
        host (fn [op args]
               (case op
                 :workspace-root workspace
                 :state-dir state
                 :temp-dir scratch
                 :caller {"session_id" "local-test" "turn" 1 "is_child" false}
                 (:env :host-env) (get @calls args)
                 :hook-env (get @calls :hook-env {})
                 :shell (start args)
                 :shell-wait (let [[id seconds] args] (snapshot (get @children id) seconds))
                 :shell-cancel (stop args)
                 :shell-attach (when-let [row (get @children args)]
                                 (when (.isAlive (:proc (:child row))) (snapshot row 0)))
                 (throw (ex-info (str "Unknown operation: " op) {}))))]
    (try (binding [vis/*host-call* host] (f {:cwd workspace :calls calls :children children}))
         (finally (run! stop (keys @children)) (fs/delete-tree root)))))
