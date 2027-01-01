(ns flow-bucket.app-deploy.03-ship
  "Stage 3 of the app-deploy flow: send the artifact to the host, into its own release folder (:releases/<release>/:
   a :file under its own name or :as, a :folder as its files). Nothing live changes: the live release is still the
   one :current-link points at. Nothing for a rollback."
  (:require [clojure.java.io :as io]
            [flow-bucket.log :as log]
            [fun-bucket.ssh.core :as ssh]))

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity {:identity identity} {:key-source key-source}))

(defn- pinned
  [{:keys [release-user node domain host-key connect-timeout-seconds] :as ctx}]
  (assoc (key-access ctx)
         :host (str release-user "@" node "." domain)
         :host-key host-key
         :connect-timeout connect-timeout-seconds))

(defn- sending
  "rsync's sources and destination for the artifact."
  [{:keys [kind dir artifact as releases release]}]
  (let [local (io/file dir artifact)
        folder (str releases "/" release "/")]
    (case kind
      :file {:sources [(.getPath local)] :dest (str folder (or as (.getName local)))}
      :folder {:sources [(str (.getPath local) "/")] :dest folder :delete true})))

(defn send-the-release
  [{:keys [release releases rollback ship-timeout-minutes current-link] :as ctx}]
  (log/step "send the release to the host")
  (if rollback
    (do (log/say {:so "nothing to send for a rollback"})
        ctx)
    (let [{:keys [sources dest] :as options} (sending ctx)]
      (log/call ssh/rsync (merge (pinned ctx) options {:mkpath true
                                                       :timeout-ms (* ship-timeout-minutes 60 1000)})
                {:trying (str "rsync " (first sources) " to " dest)
                 :found (str "release " release " is on the host")})
      ;; the folder's time orders the releases when old ones are removed
      (log/call ssh/run (assoc (pinned ctx) :command ["touch" (str releases "/" release)])
                {:trying (str "mark " release " as the newest release")
                 :so (str current-link " still points at the old release: nothing live has changed")})
      ctx)))

(defn main
  [ctx]
  (-> ctx
      send-the-release))
