(ns flow-bucket.nixos-provision.06-dns
  "Stage 6 of the nixos-provision flow: the A record <host>.<domain>, the name deploy-rs reaches the host by.
   A run here pauses before this stage (:flow/pause): it is where changing things outside the droplet begins, and
   the next stage erases it. Go on with bb flow-run nixos-provision --from nixos-provision/06-dns."
  (:require [flow-bucket.log :as log]
            [fun-bucket.digitalocean.core :as ocean]))

(defn- access
  [{:keys [credential-source]}]
  (if credential-source
    {:credential-source credential-source}
    {}))

(defn- record-found
  [{:keys [id data] record-name :name}]
  (str "record " id ": " record-name " -> " data))

(defn set-the-record
  [{:keys [host domain droplet dns-ttl] :as ctx}]
  (log/step (str "point " host "." domain " at the droplet"))
  (let [record (log/call ocean/record-set (assoc (access ctx)
                                                 :domain domain :type "A" :name host
                                                 :data (:address droplet) :ttl dns-ttl)
                         {:trying (str "make the A record " host "." domain " hold " (:address droplet) " (TTL " dns-ttl "): "
                                       "created, updated, or left as it is")
                          :found record-found
                          :so (str "deploy-rs reaches the host by this name later (fb nix deploy " host ")")})]
    (assoc ctx :record {:id (:id record) :name (str host "." domain) :data (:data record)})))

(defn ^:flow/pause main
  [ctx]
  (-> ctx
      set-the-record))
