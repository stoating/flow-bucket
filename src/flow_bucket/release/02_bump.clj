(ns flow-bucket.release.02-bump
  "Stage 2 of the release flow: set the version in each of the version files."
  (:require [bucket.spouts :as spouts]
            [flow-bucket.log :as log]
            [fun-bucket.version.core :as version]))

(defn set-the-version
  [{:keys [version version-files dir] :as ctx}]
  (log/step "set the version in the version files")
  (let [bumped (-> (version/write :version version :files version-files :dir dir)
                   (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))]
    (assoc ctx :bumped bumped)))

(defn main
  [ctx]
  (-> ctx
      set-the-version))
