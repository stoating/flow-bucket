(ns flow-bucket.nixos-provision.02-droplet
  "Stage 2 of the nixos-provision flow: create the droplet (or adopt the one of that name), wait until it is
   active, and read its address. A droplet costs money from here on: a failed run keeps it, and says so."
  (:require [flow-bucket.log :as log]
            [fun-bucket.digitalocean.core :as ocean]))

(defn- access
  [{:keys [credential-source]}]
  (if credential-source
    {:credential-source credential-source}
    {}))

(defn- minutes
  [n]
  (* n 60 1000))

(defn- droplet-found
  [host droplets]
  (if-let [there (first droplets)]
    (str "droplet " (:id there) ", " (:status there) ", " (:size_slug there))
    (str "no droplet named " host)))

(defn- droplet-decision
  [{:keys [host region size image tags]} droplets]
  (if (seq droplets)
    "adopting it (stage 01 allowed it: :adopt is on)"
    (str "creating " host " in " region " at " size ", as " image ", tagged " (log/listed tags))))

(defn- created
  [droplet]
  (str "droplet " (:id droplet) ", " (:status droplet)))

(defn create-or-adopt-the-droplet
  [{:keys [host region size image tags ssh-key-id] :as ctx}]
  (log/step "create the droplet, or adopt the one of that name")
  (let [there (-> (log/call ocean/droplets (assoc (access ctx) :name host)
                            {:trying (str "look for a droplet named " host)
                             :found (partial droplet-found host)
                             :so (partial droplet-decision ctx)})
                  first)
        droplet (or there
                    (log/call ocean/droplet-create (assoc (access ctx)
                                                          :name host :region region :size size :image image
                                                          :ssh-keys [ssh-key-id] :tags tags)
                              {:trying "create it"
                               :found created}))]
    (assoc ctx :droplet {:id (:id droplet) :adopted (some? there)})))

(defn- active-found
  [active]
  (str "droplet " (:id active) " is active, at " (:size_slug active)))

(defn wait-until-it-is-active
  [{:keys [droplet wait-timeout-minutes price] :as ctx}]
  (log/step "wait until the droplet is active")
  (let [active (log/call ocean/wait-for-droplet (assoc (access ctx)
                                                       :id (:id droplet)
                                                       :timeout-ms (minutes wait-timeout-minutes))
                         {:trying (str "look at droplet " (:id droplet) " every few seconds, for up to "
                                       wait-timeout-minutes " minutes")
                          :found active-found
                          :so (str "it costs $" (:final price) "/mo from now on, and stays if a later stage fails "
                                   "(go on with bb flow-run nixos-provision --from <that stage>)")})]
    (assoc-in ctx [:droplet :size] (:size_slug active))))

(defn- address-found
  [{:keys [address prefix-length gateway]}]
  (str address "/" prefix-length " via " gateway))

(defn read-its-address
  [{:keys [droplet] :as ctx}]
  (log/step "read its public IPv4: address, gateway, prefix length")
  (let [ipv4 (log/call ocean/public-ipv4 (assoc (access ctx) :id (:id droplet))
                       {:trying (str "read droplet " (:id droplet)
                                     "'s public network from the API (DigitalOcean has no DHCP)")
                        :found address-found
                        :so "the host's static network is set from these in hosts.json (stage 04)"})]
    (update ctx :droplet merge ipv4)))

(defn main
  [ctx]
  (-> ctx
      create-or-adopt-the-droplet
      wait-until-it-is-active
      read-its-address))
