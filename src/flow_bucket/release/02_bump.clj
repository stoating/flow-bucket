(ns flow-bucket.release.02-bump
  "Stage 2 of the release flow: set the version in each of the version files."
  (:require [flow-bucket.log :as log]
            [fun-bucket.version.core :as version]))

(defn- bumped-found
  [version bumped]
  (if (seq bumped)
    (str "changed " (log/listed bumped))
    (str "every file was at " version " already")))

(defn set-the-version
  [{:keys [version version-files dir] :as ctx}]
  (log/step "set the version in the version files")
  (let [bumped (log/call version/write {:version version :files version-files :dir dir}
                         {:trying (str "set " version " in " (log/listed (map :path version-files)))
                          :found (partial bumped-found version)})]
    (assoc ctx :bumped bumped)))

(defn main
  [ctx]
  (-> ctx
      set-the-version))
