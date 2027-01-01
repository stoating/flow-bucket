(ns flow-bucket.nixos-provision.09-shrink
  "Stage 9 of the nixos-provision flow: back to :size after the install. Power the droplet off, resize it (CPU and
   RAM only: its disk is still :size's, so it fits), power it on and check it again. Nothing to do when it is :size
   already (no :install-size)."
  (:require [flow-bucket.log :as log]
            [fun-bucket.digitalocean.core :as ocean]
            [fun-bucket.ssh.core :as ssh]))

(defn- minutes
  [n]
  (* n 60 1000))

(defn- access
  [{:keys [credential-source]}]
  (if credential-source
    {:credential-source credential-source}
    {}))

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity
    {:identity identity}
    {:key-source key-source}))

(defn- shrinking?
  [{:keys [size droplet]}]
  (not= size (:size droplet)))

(defn- act
  "Runs a droplet action and waits until it completed, saying so."
  [{:keys [droplet wait-timeout-minutes] :as ctx} {:keys [type size] :as action}]
  (let [started (log/call ocean/droplet-action (merge (access ctx) {:id (:id droplet)} action)
                          {:trying (str type (when size (str " to " size)) " droplet " (:id droplet))})]
    (log/call ocean/wait-for-action (assoc (access ctx) :id (:id started)
                                           :timeout-ms (minutes wait-timeout-minutes))
              {:trying (str "wait until action " (:id started) " (" type ") completes")
               :found (str type " completed")})))

(defn- status-found
  [now]
  (str "droplet " (:id now) " is " (:status now) ", at " (:size_slug now)))

(defn- off-decision
  [now]
  (if (= "off" (:status now))
    "it is off already"
    "shutting it down"))

(defn power-off
  [{:keys [droplet] :as ctx}]
  (log/step "power the droplet off")
  (let [now (log/call ocean/droplet (assoc (access ctx) :id (:id droplet))
                      {:trying (str "look at droplet " (:id droplet))
                       :found status-found
                       :so off-decision})]
    (when-not (= "off" (:status now))
      (act ctx {:type "shutdown"}))
    ctx))

(defn resize
  [{:keys [size] :as ctx}]
  (log/step (str "resize it back to " size ", CPU and RAM only"))
  (log/say {:so (str "resizing without the disk: it is still " size "'s, so it fits")})
  (act ctx {:type "resize" :size size :disk false})
  (assoc-in ctx [:droplet :size] size))

(defn power-on
  [{:keys [droplet wait-timeout-minutes] :as ctx}]
  (log/step "power it on")
  (act ctx {:type "power_on"})
  (log/call ocean/wait-for-droplet (assoc (access ctx) :id (:id droplet)
                                          :timeout-ms (minutes wait-timeout-minutes))
            {:trying (str "look at droplet " (:id droplet) " until it is active, for up to " wait-timeout-minutes
                          " minutes")
             :found status-found
             :so "checking the system came back"})
  ctx)

(defn- state-found
  [size lines]
  (str "the system is " (first lines) " at " size))

(defn check-it-again
  [{:keys [admin-user droplet host-key wait-timeout-minutes] :as ctx}]
  (log/step "check it is running again")
  (let [pinned (merge (key-access ctx) {:host (str admin-user "@" (:address droplet)) :host-key host-key})]
    (log/call ssh/wait (assoc pinned :timeout-ms (minutes wait-timeout-minutes))
              {:trying (str "ssh " (:host pinned) " until it lets us in")
               :found "the admin can log in"})
    (let [state (-> (log/call ssh/run (assoc pinned :command ["systemctl" "is-system-running" "--wait" "||" "true"])
                              {:trying "systemctl is-system-running --wait"
                               :found (partial state-found (:size droplet))})
                    first)]
      (when-not (= "running" state)
        (throw (ex-info (str "after the resize, the system is " state ", not running: "
                             "ssh in and look (systemctl --failed)")
                        {})))
      (log/say {:so "the resize worked"})))
  ctx)

(defn main
  [ctx]
  (log/say {:found (str "the droplet is " (-> ctx :droplet :size) "; it should end at " (:size ctx))
            :so (when-not (shrinking? ctx) "nothing to shrink")})
  (if (shrinking? ctx)
    (-> ctx
        power-off
        resize
        power-on
        check-it-again)
    ctx))
