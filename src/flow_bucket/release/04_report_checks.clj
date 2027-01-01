(ns flow-bucket.release.04-report-checks
  "Stage 4 of the release flow (the check job): report the checks, as the checks flow does; it fails when one
   failed. It runs after a failed stage too."
  (:require [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.checks.core :as checks]
            [fun-bucket.github.core :as github]))

(defn- table-found
  [table]
  (str "a table of " (count (remove str/blank? (str/split-lines table))) " lines"))

(defn- summary-decision
  [written]
  (when written
    "added it to the run's summary"))

(defn add-the-results-to-the-summary
  [{:keys [checks results only ids summary] :as ctx}]
  (log/step "add the results to the run's summary")
  (let [table (log/call checks/table {:checks checks :results results :only (if (seq ids) ids only)}
                        {:trying "make a table of each check's result"
                         :found table-found})]
    (log/call github/add-summary {:text (str "## " (:title summary) "\n\n" table)}
              {:trying "add it to the run's summary on GitHub"
               :so summary-decision})
    (assoc ctx :table table)))

(defn check-every-check-passed
  [{:keys [checks results only ids] :as ctx}]
  (log/step "check every check passed")
  (log/call checks/report {:checks checks :results results :only (if (seq ids) ids only)}
            {:trying "the results, one by one: a failed check fails this stage, and the run"
             :found "every check passed"
             :so "the checks pass"})
  ctx)

(defn ^:flow/always main
  [ctx]
  (-> ctx
      add-the-results-to-the-summary
      check-every-check-passed))
