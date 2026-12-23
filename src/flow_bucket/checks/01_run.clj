(ns flow-bucket.checks.01-run
  "Stage 1 of the checks flow: run the checks (those whose ids are given, else the config's :only, else all)."
  (:require [bucket.spouts :as spouts]
            [flow-bucket.log :as log]
            [fun-bucket.checks.core :as checks]))

(defn run-the-checks
  [{:keys [checks only ids] :as ctx}]
  (log/step "run the checks")
  (let [chosen (-> (checks/check :checks checks :only (if (seq ids) ids only))
                   (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
        ;; every check runs, even after one failed, and the results are its value: no :throw-fn, the report
        ;; stage says how they went
        results (-> (checks/run :checks chosen)
                    (spouts/spill :stdout [:logs :errors]))]
    (assoc ctx :results results)))

(defn main
  [ctx & ids]
  (-> ctx
      (dissoc :ids)
      (cond-> (seq ids) (assoc :ids (vec ids)))
      run-the-checks))
