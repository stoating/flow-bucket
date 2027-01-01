(ns flow-bucket.app-deploy.04-release
  "Stage 4 of the app-deploy flow: make the release live. :current-link points at it (replaced in one step: a new
   symlink renamed over the old), :previous-link at the release it replaced, and :service, when there is one,
   restarts. For a rollback, the two swap. A run here pauses before this stage (:flow/pause)."
  (:require [flow-bucket.log :as log]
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

(defn- relink
  "The remote command that points the symlink `link` in `releases` at `target`, replacing it in one step."
  [releases link target]
  ["ln" "-sfn" target (str releases "/." link "-new") "&&"
   "mv" "-T" (str releases "/." link "-new") (str releases "/" link)])

(defn links
  "What the two links point at after the release: {:current :previous}."
  [{:keys [rollback release current previous]}]
  (cond
    rollback {:current previous :previous current}
    ;; the same release again: nothing to move it from
    (= release current) {:current release :previous previous}
    :else {:current release :previous current}))

(defn switch-current
  [{:keys [releases current current-link previous-link] :as ctx}]
  (log/step "make the release current")
  (let [{new-current :current new-previous :previous} (links ctx)
        command (cond-> (relink releases current-link new-current)
                  new-previous (into (cons "&&" (relink releases previous-link new-previous))))]
    (log/call ssh/run (assoc (pinned ctx) :command command)
              {:trying (str current-link " -> " new-current
                            (when new-previous (str ", " previous-link " -> " new-previous)))
               :found (str new-current " is current")
               :so (when (= new-current current) "it was already: this sends the same release again")})
    (assoc ctx :released new-current :replaced current :linked {:current new-current :previous new-previous})))

(defn restart-the-service
  [{:keys [service] :as ctx}]
  (log/step "restart the service")
  (if-not service
    (do (log/say {:so "no :service to restart: what serves the releases reads the new one as it is"})
        ctx)
    (do (log/call ssh/run (assoc (pinned ctx) :command ["sudo" "systemctl" "restart" service])
                  {:trying (str "sudo systemctl restart " service)
                   :found (str service " restarted")
                   :so "checking it answers next"})
        ctx)))

(defn ^:flow/pause main
  [ctx]
  (-> ctx
      switch-current
      restart-the-service))
