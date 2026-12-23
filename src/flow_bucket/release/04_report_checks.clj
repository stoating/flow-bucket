(ns flow-bucket.release.04-report-checks
  "Stage 4 of the release flow (the check job): report the checks, as the checks flow does; it fails when one
   failed. It runs after a failed stage too."
  (:require [flow-bucket.log :as log]
            [fun-bucket.checks.core :as checks]
            [fun-bucket.github.core :as github]))

(defn add-the-results-to-the-summary
  [{:keys [checks results only ids summary] :as ctx}]
  (log/step "add the results to the run's summary")
  (let [table (-> (checks/table :checks checks :results results :only (if (seq ids) ids only))
                  log/spill)]
    (-> (github/add-summary :text (str "## " (:title summary) "\n\n" table))
        log/spill)
    (assoc ctx :table table)))

(defn check-every-check-passed
  [{:keys [checks results only ids] :as ctx}]
  (log/step "check every check passed")
  (-> (checks/report :checks checks :results results :only (if (seq ids) ids only))
      log/spill)
  ctx)

(defn ^:flow/always main
  [ctx]
  (-> ctx
      add-the-results-to-the-summary
      check-every-check-passed))
