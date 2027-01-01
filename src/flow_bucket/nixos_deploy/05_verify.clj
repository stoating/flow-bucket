(ns flow-bucket.nixos-deploy.05-verify
  "Stage 5 of the nixos-deploy flow: the node runs the system stage 2 built, systemd is running with no failed units,
   and the node's sites answer over HTTPS."
  (:require [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.http.core :as http]
            [fun-bucket.ssh.core :as ssh]))

(defn- minutes
  [n]
  (* n 60 1000))

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity
    {:identity identity}
    {:key-source key-source}))

(defn- pinned
  [{:keys [deploy-user node domain host-key] :as ctx}]
  (assoc (key-access ctx) :host (str deploy-user "@" node "." domain) :host-key host-key))

(defn- running-found
  [lines]
  (str "the node runs " (first lines)))

(defn check-it-runs-the-new-system
  [{:keys [system] :as ctx}]
  (log/step "check the node runs the system that was built")
  (let [running (-> (log/call ssh/run (assoc (pinned ctx) :command ["readlink" "-f" "/run/current-system"])
                              {:trying "readlink -f /run/current-system"
                               :found running-found})
                    first)]
    (when-not (= system running)
      (throw (ex-info (str "the node runs " running ", not " system ": magic rollback may have put the old system "
                           "back. See the deploy's log above.")
                      {})))
    (log/say {:so "it is the new system"})
    ctx))

(defn- blank-line?
  [line]
  (str/blank? line))

(defn- state-found
  [lines]
  (str "the system is " (first lines)))

(defn- failed-found
  [lines]
  (let [failed (remove blank-line? lines)]
    (if (seq failed)
      (str (count failed) " failed units: " (log/listed failed))
      "no failed units")))

(defn check-it-is-running
  [ctx]
  (log/step "check systemd: running, no failed units")
  ;; --wait waits out "starting"; "|| true": a degraded system answers, not a failed ssh
  (let [state (-> (log/call ssh/run (assoc (pinned ctx)
                                           :command ["systemctl" "is-system-running" "--wait" "||" "true"])
                            {:trying "systemctl is-system-running --wait"
                             :found state-found})
                  first)
        failed (->> (log/call ssh/run (assoc (pinned ctx) :command ["systemctl" "--failed" "--no-legend" "--plain"])
                              {:trying "systemctl --failed"
                               :found failed-found})
                    (remove blank-line?))]
    (when (seq failed)
      (throw (ex-info (str "failed units:\n" (str/join "\n" failed)) {})))
    (when-not (= "running" state)
      (throw (ex-info (str "the system is " state ", not running") {})))
    (log/say {:so "the system is healthy"})
    ctx))

(defn- site-is-healthy
  [timeout-ms url]
  (log/call http/wait {:url url :timeout-ms timeout-ms}
            {:trying (str "GET " url " until it answers 2xx")
             :found (str url " is healthy")}))

(defn check-the-sites
  [{:keys [node sites wait-timeout-minutes] :as ctx}]
  (log/step "check the node's sites answer over HTTPS")
  (let [urls (get sites node [])]
    (log/say {:found (str (count urls) " sites for " node " in the config"
                          (when (seq urls) (str ": " (log/listed urls))))
              :so (when (empty? urls) "nothing to check")})
    (run! (partial site-is-healthy (minutes wait-timeout-minutes)) urls)
    (when (seq urls)
      (log/say {:so "every site is healthy"}))
    (assoc ctx :verified true)))

(defn main
  [ctx]
  (-> ctx
      check-it-runs-the-new-system
      check-it-is-running
      check-the-sites))
