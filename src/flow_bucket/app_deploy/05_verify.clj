(ns flow-bucket.app-deploy.05-verify
  "Stage 5 of the app-deploy flow: the app answers its health check. When it doesn't, put the release it replaced
   back (current and previous as they were, the service restarted) and fail: the old release serves again."
  (:require [flow-bucket.log :as log]
            [fun-bucket.http.core :as http]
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
  [releases link target]
  ["ln" "-sfn" target (str releases "/." link "-new") "&&"
   "mv" "-T" (str releases "/." link "-new") (str releases "/" link)])

(defn- healthy?
  [{:keys [health health-contains wait-timeout-minutes]}]
  (try
    (log/call http/wait (cond-> {:url health :timeout-ms (* wait-timeout-minutes 60 1000)}
                          health-contains (assoc :contains health-contains))
              {:trying (str "GET " health " until it answers 2xx"
                            (when health-contains (str ", containing \"" health-contains "\""))
                            " (up to " wait-timeout-minutes " minutes)")
               :found (str health " is healthy")})
    true
    (catch clojure.lang.ExceptionInfo _
      false)))

(defn put-the-old-release-back
  "The two links back as stage 1 found them; :service restarted."
  [{:keys [service releases released current previous current-link previous-link] :as ctx}]
  (log/step (str "put the old release back (" released " failed its health check)"))
  (when-not current
    (throw (ex-info (str released " failed its health check, and there was no release before it to put back") {})))
  (let [command (cond-> (relink releases current-link current)
                  previous (into (cons "&&" (relink releases previous-link previous)))
                  service (into ["&&" "sudo" "systemctl" "restart" service]))]
    (log/call ssh/run (assoc (pinned ctx) :command command)
              {:trying (str current-link " -> " current (when previous (str ", " previous-link " -> " previous))
                            (when service (str ", and restart " service)))
               :found (str current " is current again")}))
  (log/say {:so "the health check runs once more, for the old release"})
  (healthy? ctx))

(defn check-it-answers
  [{:keys [released] :as ctx}]
  (log/step "check the app answers")
  (if (healthy? ctx)
    (do (log/say {:so (str released " is live")})
        (assoc ctx :verified true))
    (let [recovered? (put-the-old-release-back ctx)]
      (throw (ex-info (str released " failed its health check, so the release before it is current again"
                           (if recovered? ", and it answers." ", but it doesn't answer either: look at the host.")
                           " See the log above.")
                      {})))))

(defn main
  [ctx]
  (-> ctx
      check-it-answers))
