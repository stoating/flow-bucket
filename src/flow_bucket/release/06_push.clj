(ns flow-bucket.release.06-push
  "Stage 6 of the release flow (the publish job, after the deploy): push the branch and the tag.
   It leaves the machine: only the workflow runs it. (The workflow then publishes the GitHub release.)"
  (:require [bucket.spouts :as spouts]
            [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]
            [fun-bucket.github.core :as github]))

(defn push-the-branch
  [{:keys [dir branch] :as ctx}]
  (log/step "push the branch")
  (-> (git/push :remote "origin" :branch branch :dir dir)
      (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
  ctx)

(defn push-the-tag
  [{:keys [dir tag] :as ctx}]
  (log/step "push the tag")
  (-> (git/push :remote "origin" :branch tag :dir dir)
      (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
  ctx)

(defn say-what-was-released
  [{:keys [version commit branch tag summary] :as ctx}]
  (log/step "say what was released, in the run's summary")
  (let [text (str "## " (:title summary) "\n\n"
                  "Released " version ": pushed " commit " to " branch ", tagged " tag ".")]
    (-> (github/add-summary :text text)
        (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error))))
  ctx)

(defn ^:flow/publishes main
  [ctx]
  (-> ctx
      push-the-branch
      push-the-tag
      say-what-was-released))
