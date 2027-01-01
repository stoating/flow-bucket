(ns flow-bucket.mirror.03-commit
  "Stage 3 of the mirror flow: commit everything the copy changed in the target; nothing when it changed nothing."
  (:require [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]))

(def ^:private source-placeholder
  "A placeholder in the commit message for the commit being mirrored: {repository}, {sha} or {short-sha},
   capturing its key."
  #"\{(repository|sha|short-sha)\}")

(defn- changed-found
  [changed]
  (str (count changed) " changed files" (when (seq changed) (str ": " (log/listed changed)))))

(defn- changed-decision
  [changed]
  (if (seq changed)
    "committing them next"
    "nothing changed: there will be no commit"))

(defn stage-everything
  [{:keys [dir] :as ctx}]
  (log/step "stage every change in the target")
  (log/call git/add {:all true :dir dir}
            {:trying (str "git add --all in " dir)})
  (let [changed (log/call git/diff {:staged true :name-status true :dir dir}
                          {:trying "look at what changed"
                           :found changed-found
                           :so changed-decision})]
    (assoc ctx :changed changed)))

(defn- source-value
  [source [_ k]]
  (->> k keyword (get source) str))

(defn- with-source
  "{repository}, {sha} and {short-sha} in `text`, from the commit being mirrored."
  [source text]
  (str/replace text source-placeholder (partial source-value source)))

(defn- committed
  [first-paragraph commit]
  (str "committed " commit ": " first-paragraph))

(defn commit-the-changes
  [{:keys [dir changed message committer source] :as ctx}]
  (log/step "commit the changes")
  (if (empty? changed)
    (do (log/say {:so "nothing to commit: the copy changed nothing in the target"})
        (assoc ctx :commit nil))
    (let [paragraphs (->> (if (string? message) [message] message)
                          (mapv (partial with-source source)))]
      (log/call git/commit {:message paragraphs :committer committer :dir dir}
                {:trying (str "git commit, as " (:name committer))})
      (let [commit (log/call git/head {:dir dir}
                             {:trying "read the commit"
                              :found (partial committed (first paragraphs))
                              :so "the push stage sends it (only the workflow runs that)"})]
        (assoc ctx :commit commit)))))

(defn main
  [ctx]
  (-> ctx
      stage-everything
      commit-the-changes))
