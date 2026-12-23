(ns flow-bucket.release.05-commit
  "Stage 5 of the release flow (the publish job): commit the version files and tag the commit, here only.
   (The workflow then deploys: nothing is pushed until that worked.)"
  (:require [bucket.spouts :as spouts]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]))

(defn- with-version
  [version text]
  (str/replace text "{version}" version))

(defn commit-the-version-files
  [{:keys [dir bumped message committer version] :as ctx}]
  (log/step "commit the version files")
  (if (empty? bumped)
    (log/note {:not-committed "the version files were at the version already"})
    (let [paragraphs (->> (if (string? message) [message] message)
                          (mapv (partial with-version version)))]
      (-> (git/add :paths bumped :dir dir)
          (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
      (-> (git/commit :message paragraphs :committer committer :dir dir)
          (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))))
  ctx)

(defn tag-the-commit
  [{:keys [dir tag version] :as ctx}]
  (log/step "tag the commit")
  (-> (git/tag :name tag :message (str "Release " version) :dir dir)
      (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
  (let [commit (-> (git/head :dir dir)
                   (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))]
    (assoc ctx :commit commit)))

(defn main
  [ctx]
  (-> ctx
      commit-the-version-files
      tag-the-commit))
