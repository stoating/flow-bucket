(ns flow-bucket.nixos-provision.08-verify
  "Stage 8 of the nixos-provision flow: the installed system lets the admin in, pinned to the host key from stage
   3; it is running with no failed units; and its sites answer over HTTPS."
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

(defn- admin-at
  [{:keys [admin-user droplet]}]
  (str admin-user "@" (:address droplet)))

(defn- pinned
  [{:keys [host-key] :as ctx}]
  (assoc (key-access ctx) :host (admin-at ctx) :host-key host-key))

(defn wait-for-the-new-system
  [{:keys [wait-timeout-minutes host-key] :as ctx}]
  (log/step "wait until the admin can log in, pinned to the generated host key")
  (log/call ssh/wait (assoc (pinned ctx) :timeout-ms (minutes wait-timeout-minutes))
            {:trying (str "ssh " (admin-at ctx) " until it lets us in, accepting only " host-key)
             :found "the admin can log in, and the host showed the key made for it"})
  ctx)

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
  [{:keys [sites wait-timeout-minutes] :as ctx}]
  (log/step "check the sites answer over HTTPS")
  (log/say {:found (str (count sites) " sites in the config" (when (seq sites) (str ": " (log/listed sites))))
            :so (when (empty? sites) "nothing to check")})
  (when (seq sites)
    (run! (partial site-is-healthy (minutes wait-timeout-minutes)) sites)
    (log/say {:so "every site is healthy"}))
  (assoc ctx :verified true))

(defn main
  [ctx]
  (-> ctx
      wait-for-the-new-system
      check-it-is-running
      check-the-sites))
