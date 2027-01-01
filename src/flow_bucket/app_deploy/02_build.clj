(ns flow-bucket.app-deploy.02-build
  "Stage 2 of the app-deploy flow: run the config's :build commands (tests, then the build, as checks: each runs,
   and any failing fails the stage), then check the artifact is there. Nothing for a rollback."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.checks.core :as checks]))

(defn- results-found
  [results]
  (str/join ", " (for [[id {:keys [status seconds]}] results]
                   (str (name id) " " (name status) (when seconds (str " in " seconds "s"))))))

(defn run-the-build
  [{:keys [build dir rollback] :as ctx}]
  (log/step "build it")
  (if rollback
    (do (log/say {:so "nothing to build for a rollback"})
        ctx)
    (do
      (when-not (= (.getCanonicalPath (io/file dir)) (.getCanonicalPath (io/file ".")))
        (throw (ex-info (str "the build runs here, in " (.getCanonicalPath (io/file ".")) ": run the flow from " dir)
                        {})))
      (log/call checks/run {:checks build}
                {:trying (str "run " (log/listed (map (comp name :id) build)))
                 :found results-found
                 :so "built"})
      ctx)))

(defn- artifact-file
  [{:keys [dir artifact]}]
  (io/file dir artifact))

(defn check-the-artifact
  [{:keys [kind artifact rollback] :as ctx}]
  (log/step "check the artifact")
  (if rollback
    ctx
    (let [f (artifact-file ctx)
          ok? (case kind
                :file (.isFile f)
                :folder (.isDirectory f))]
      (when-not ok?
        (throw (ex-info (str artifact " isn't there after the build (a " (name kind)
                             " was expected): check :artifact against what :build makes")
                        {})))
      (log/say {:found (str artifact (when (= :file kind) (str ", " (quot (.length f) 1024) " KiB")))})
      ctx)))

(defn main
  [ctx]
  (-> ctx
      run-the-build
      check-the-artifact))
