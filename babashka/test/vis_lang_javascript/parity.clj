(ns vis-lang-javascript.parity
  "Run the shared tool calls under the local SDK. Print their JSON results."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [vis-lang-javascript.host :as host]))

(defn- swap-keys [from to value]
  (walk/postwalk (fn [x] (if (map? x) (update-keys x #(keyword (str/replace (name %) from to))) x)) value))

(defn -main [cwd fixture]
  (let [steps (:tools (json/parse-string (slurp fixture) true))
        tools (into {} (map (fn [{:keys [id fn]}] [(name id) fn]))
                    (get-in (load-file "extension.bb") [:vis/extension :tools]))]
    (host/with-workspace
      (fn [_]
        (println
         (json/generate-string
          (mapv (fn [{:keys [id options args]}]
                  (let [tool (get tools id)
                        result (apply tool (concat args [(assoc (swap-keys "_" "-" options) :cwd cwd)]))]
                    (swap-keys "-" "_" result)))
                steps)))))))
