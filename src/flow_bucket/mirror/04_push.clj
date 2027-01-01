(ns flow-bucket.mirror.04-push
  "Stage 4 of the mirror flow: push the commit, when there is one, and say so in the run's summary.
   It leaves the machine: only the workflow runs it."
  (:require [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]
            [fun-bucket.github.core :as github]))

(defn push-the-commit
  [{:keys [dir commit] :as ctx}]
  (log/step "push the commit, with the key the target was checked out with")
  (if commit
    (log/call git/push {:dir dir}
              {:trying (str "push " commit)
               :found "pushed"})
    (log/say {:so "nothing to push: the target was up to date"}))
  ctx)

(defn say-what-was-pushed
  [{:keys [commit target changed summary] :as ctx}]
  (log/step "say what was pushed, in the run's summary")
  (let [what (if commit
               (str "Pushed " commit " to " target ": " (count changed) " files changed.")
               (str target " was already up to date."))]
    (log/call github/add-summary {:text (str "## " (:title summary) "\n\n" what)}
              {:found what
               :so "saying so in the run's summary"}))
  ctx)

(defn ^:flow/publishes main
  [ctx]
  (-> ctx
      push-the-commit
      say-what-was-pushed))
