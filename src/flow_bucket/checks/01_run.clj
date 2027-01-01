(ns flow-bucket.checks.01-run
  "Stage 1 of the checks flow: run the checks (those whose ids are given, else the config's :only, else all)."
  (:require [flow-bucket.log :as log]
            [fun-bucket.checks.core :as checks]))

(defn- id-text
  [{:keys [id]}]
  (name id))

(defn- failed?
  [results {:keys [id]}]
  (= :failed (get-in results [id :status])))

(defn- chosen-text
  [checks chosen]
  (str (if (= (count chosen) (count checks))
         (str "every check (" (count chosen) ")")
         (str (count chosen) " of the " (count checks) " checks"))
       ": " (log/listed (map id-text chosen))))

(defn- results-found
  [chosen results]
  (let [failed (filter (partial failed? results) chosen)]
    (str (- (count chosen) (count failed)) " passed, " (count failed) " failed"
         (when (seq failed) (str ": " (log/listed (map id-text failed)))))))

(defn- results-decision
  [chosen results]
  (if (some (partial failed? results) chosen)
    "the report stage fails the run"
    "the report stage passes"))

(defn run-the-checks
  [{:keys [checks only ids] :as ctx}]
  (log/step "run the checks")
  (let [chosen (log/call checks/check {:checks checks :only (if (seq ids) ids only)}
                         {:trying (str "take the checks to run" (when (seq (if (seq ids) ids only)) ", only some"))
                          :found (partial chosen-text checks)})
        ;; the results are its value, failed or not (:keep-going): the report stage says how they went
        results (log/call checks/run {:checks chosen}
                          {:trying "run them, each even after one failed"
                           :found (partial results-found chosen)
                           :so (partial results-decision chosen)
                           :keep-going true})]
    (assoc ctx :results results)))

(defn main
  [ctx & ids]
  (-> ctx
      (dissoc :ids)
      (cond-> (seq ids) (assoc :ids (vec ids)))
      run-the-checks))
