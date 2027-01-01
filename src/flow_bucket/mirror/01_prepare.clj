(ns flow-bucket.mirror.01-prepare
  "Stage 1 of the mirror flow: check the config, and note the commit being mirrored.
   (The workflow then checks the target out, the only step with the deploy key.)"
  (:require [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.-base.path.core :as path]
            [fun-bucket.github.core :as github]))

(def ^:private repository-pattern
  "A GitHub repository, owner/name: stoating/bucket."
  #"[\w.-]+/[\w.-]+")

(defn- copy-problem
  [{:keys [from to exclude] :as entry}]
  (cond
    (not (path/relative-path? from))
    (str "a copy needs :from, a path in this repository: " (pr-str entry))

    (not (path/relative-path? to))
    (str "copy " from ": :to must be a path in the target (\".\" for its top)")

    (not (and (or (nil? exclude) (vector? exclude)) (every? path/relative-path? exclude)))
    (str "copy " from ": :exclude must be a vector of paths inside " from)))

(defn- config-problems
  [{:keys [target copy dir message committer]}]
  (concat
   (when-not (and (string? target) (re-matches repository-pattern target))
     ["the context needs :target, the repository to mirror to, as \"owner/name\""])
   (if (and (vector? copy) (seq copy))
     (keep copy-problem copy)
     ["the context needs :copy, a vector of {:from :to :exclude}"])
   (when-not (path/relative-path? dir)
     [":dir must be a path in this repository, where the target is checked out"])
   (when-not (or (string? message) (and (vector? message) (seq message) (every? string? message)))
     [":message must be a string, or a vector of paragraphs"])
   (when-not (and (-> committer :name string?) (-> committer :email string?))
     ["the context needs :committer {:name :email}"])))

(defn check-the-config
  [{:keys [copy target dir] :as ctx}]
  (log/step "check the mirror config")
  (when-let [problems (seq (config-problems ctx))]
    (-> (str/join "\n" problems)
        (ex-info {})
        throw))
  (log/say {:found (str "a complete config: mirror " (log/listed (map :from copy)) " to " target)
            :so (str "the target is checked out in " dir " next (by the workflow, with its deploy key)")})
  ctx)

(defn- source-found
  [source]
  (str (:repository source) " at " (:sha source)))

(defn note-the-source
  [ctx]
  (log/step "note the commit being mirrored")
  (let [source (log/call github/run-info {}
                         {:trying "read the run's repository and commit"
                          :found source-found
                          :so "the commit message names it, for the target's history"})]
    (assoc ctx :source source)))

(defn main
  [ctx]
  (-> ctx
      check-the-config
      note-the-source))
