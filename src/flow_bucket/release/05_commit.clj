(ns flow-bucket.release.05-commit
  "Stage 5 of the release flow (the publish job): commit the version files and tag the commit, here only.
   (The workflow then deploys: nothing is pushed until that worked.)"
  (:require [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]))

(defn- with-version
  [version text]
  (str/replace text "{version}" version))

(defn commit-the-version-files
  [{:keys [dir bumped message committer version] :as ctx}]
  (log/step "commit the version files")
  (if (empty? bumped)
    (log/say {:so (str "nothing to commit: the version files were at " version " already")})
    (let [paragraphs (->> (if (string? message) [message] message)
                          (mapv (partial with-version version)))]
      (log/call git/add {:paths bumped :dir dir}
                {:trying (str "git add " (log/listed bumped))})
      (log/call git/commit {:message paragraphs :committer committer :dir dir}
                {:trying (str "git commit, as " (:name committer))
                 :found (str "committed " (log/listed bumped) ": " (first paragraphs))})))
  ctx)

(defn- tagged
  [tag commit]
  (str "tagged " commit " " tag))

(defn tag-the-commit
  [{:keys [dir tag version committer] :as ctx}]
  (log/step "tag the commit")
  (log/call git/tag {:name tag :message (str "Release " version) :committer committer :dir dir}
            {:trying (str "git tag " tag)})
  (let [commit (log/call git/head {:dir dir}
                         {:trying "read the commit it tags"
                          :found (partial tagged tag)
                          :so "the publish job pushes them, after the deploy"})]
    (assoc ctx :commit commit)))

(defn main
  [ctx]
  (-> ctx
      commit-the-version-files
      tag-the-commit))
