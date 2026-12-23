(ns flow-bucket.mirror.03-commit
  "Stage 3 of the mirror flow: commit everything the copy changed in the target; nothing when it changed nothing."
  (:require [bucket.spouts :as spouts]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]))

(def ^:private source-placeholder
  "A placeholder in the commit message for the commit being mirrored: {repository}, {sha} or {short-sha},
   capturing its key."
  #"\{(repository|sha|short-sha)\}")

(defn stage-everything
  [{:keys [dir] :as ctx}]
  (log/step "stage every change in the target")
  (-> (git/add :all true :dir dir)
      (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
  (let [changed (-> (git/diff :staged true :name-status true :dir dir)
                    (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))]
    (assoc ctx :changed changed)))

(defn- source-value
  [source [_ k]]
  (->> k keyword (get source) str))

(defn- with-source
  "{repository}, {sha} and {short-sha} in `text`, from the commit being mirrored."
  [source text]
  (str/replace text source-placeholder (partial source-value source)))

(defn commit-the-changes
  [{:keys [dir changed message committer source] :as ctx}]
  (log/step "commit the changes")
  (if (empty? changed)
    (do (log/note {:not-committed "the copy changed nothing in the target"})
        (assoc ctx :commit nil))
    (let [paragraphs (->> (if (string? message) [message] message)
                          (mapv (partial with-source source)))]
      (-> (git/commit :message paragraphs :committer committer :dir dir)
          (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
      (let [commit (-> (git/head :dir dir)
                       (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))]
        (assoc ctx :commit commit)))))

(defn main
  [ctx]
  (-> ctx
      stage-everything
      commit-the-changes))
