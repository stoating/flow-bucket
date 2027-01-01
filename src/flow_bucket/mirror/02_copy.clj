(ns flow-bucket.mirror.02-copy
  "Stage 2 of the mirror flow: empty the target's checkout (all but .git) and copy each of :copy into it."
  (:require [clojure.java.io :as io]
            [flow-bucket.log :as log]
            [fun-bucket.files.core :as files]
            [fun-bucket.git.core :as git]))

(defn- top-found
  [top]
  (str "its repository is at " top))

(defn check-the-checkout
  [{:keys [dir] :as ctx}]
  (log/step "check :dir is the target's own checkout")
  ;; it is emptied next: it must be the top of the target's repository, not a folder inside ours
  (let [top (log/call git/root {:dir dir}
                      {:trying (str "ask git where " dir "'s repository starts")
                       :found top-found})]
    (when-not (= (-> top io/file .getCanonicalFile)
                 (-> dir io/file .getCanonicalFile))
      (-> (str dir " is not the target's own checkout (its repository is " top
               "): check the target out there first")
          (ex-info {})
          throw))
    (log/say {:so "it is the target's own checkout: safe to empty"}))
  ctx)

(defn- planned-found
  [planned]
  (str (count planned) " sources, ready to copy"))

(defn check-the-sources
  [{:keys [copy dir] :as ctx}]
  (log/step "check the sources can be copied")
  (log/call files/copy {:copies copy :into dir :dry-run true}
            {:trying "a dry run of the copy: every source there, none a link"
             :found planned-found
             :so "emptying the checkout next: nothing is removed before this check passed"})
  ctx)

(defn- removed-found
  [dir removed]
  (str "removed " (count removed) " names from " dir))

(defn empty-the-checkout
  [{:keys [dir] :as ctx}]
  (log/step "empty the checkout, but .git")
  (log/call files/empty-dir {:dir dir :keep [".git"]}
            {:trying (str "delete everything in " dir " but .git")
             :found (partial removed-found dir)
             :so "what the copy doesn't bring back shows as deleted in the commit"})
  ctx)

(defn- copies-found
  [copies]
  (str "copied " (reduce + (map :files copies)) " files from " (log/listed (map :from copies))))

(defn copy-the-sources
  [{:keys [copy dir] :as ctx}]
  (log/step "copy the sources into it")
  (let [copies (log/call files/copy {:copies copy :into dir}
                         {:trying (str "copy " (log/listed (map :from copy)) " into " dir)
                          :found copies-found})]
    (assoc ctx :copies copies)))

(defn main
  [ctx]
  (-> ctx
      check-the-checkout
      check-the-sources
      empty-the-checkout
      copy-the-sources))
