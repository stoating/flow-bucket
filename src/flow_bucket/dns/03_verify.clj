(ns flow-bucket.dns.03-verify
  "Stage 3 of the dns flow: read the domain's records again: each record of the config is as it says. (Resolvers
   may still answer with the old values until their TTL runs out.)"
  (:require [clojure.string :as str]
            [flow-bucket.dns.01-plan :as plan]
            [flow-bucket.log :as log]
            [fun-bucket.digitalocean.core :as ocean]))

(defn- access
  [{:keys [credential-source]}]
  (if credential-source {:credential-source credential-source} {}))

(defn check-the-records
  [{:keys [domain records ttl] :as ctx}]
  (log/step (str "check " domain "'s records"))
  (let [existing (log/call ocean/records (assoc (access ctx) :domain domain)
                           {:trying (str "list " domain "'s records again")
                            :found (fn [found] (str (count found) " records"))})
        off (remove (comp #{:none} :action) (map (partial plan/change existing ttl) records))]
    (when (seq off)
      (throw (ex-info (str "not as the config says:\n"
                           (str/join "\n" (map (fn [{:keys [wanted]}] (str (:type wanted) " " (:name wanted))) off)))
                      {})))
    (log/say {:so "every record is as the config says (resolvers catch up within each record's TTL)"})
    (assoc ctx :verified true)))

(defn main
  [ctx]
  (-> ctx
      check-the-records))
