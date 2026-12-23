(ns flow-bucket.mirror.02-copy
  "Stage 2 of the mirror flow: empty the target's checkout (all but .git) and copy each of :copy into it."
  (:require [bucket.spouts :as spouts]
            [clojure.java.io :as io]
            [flow-bucket.log :as log]
            [fun-bucket.files.core :as files]
            [fun-bucket.git.core :as git]))

(defn check-the-checkout
  [{:keys [dir] :as ctx}]
  (log/step "check :dir is the target's own checkout")
  ;; it is emptied next: it must be the top of the target's repository, not a folder inside ours
  (let [top (-> (git/root :dir dir) (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))]
    (when-not (= (-> top io/file .getCanonicalFile)
                 (-> dir io/file .getCanonicalFile))
      (-> (str dir " is not the target's own checkout (its repository is " top
               "): check the target out there first")
          (ex-info {})
          throw)))
  ctx)

(defn check-the-sources
  [{:keys [copy dir] :as ctx}]
  (log/step "check the sources can be copied")
  (-> (files/copy :copies copy :into dir :dry-run true)
      (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
  ctx)

(defn empty-the-checkout
  [{:keys [dir] :as ctx}]
  (log/step "empty the checkout, but .git")
  (-> (files/empty-dir :dir dir :keep [".git"])
      (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))
  ctx)

(defn copy-the-sources
  [{:keys [copy dir] :as ctx}]
  (log/step "copy the sources into it")
  (let [copies (-> (files/copy :copies copy :into dir)
                   (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))]
    (assoc ctx :copies copies)))

(defn main
  [ctx]
  (-> ctx
      check-the-checkout
      check-the-sources
      empty-the-checkout
      copy-the-sources))
