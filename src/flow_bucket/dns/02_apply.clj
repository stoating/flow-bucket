(ns flow-bucket.dns.02-apply
  "Stage 2 of the dns flow: apply the changes stage 1 worked out: set the records to create or update, delete the
   ones that must go. A run here pauses before this stage (:flow/pause)."
  (:require [flow-bucket.log :as log]
            [fun-bucket.digitalocean.core :as ocean]))

(defn- access
  [{:keys [credential-source]}]
  (if credential-source {:credential-source credential-source} {}))

(defn- apply-one
  [{:keys [domain] :as ctx} {:keys [action wanted records]}]
  (let [{:keys [type data ttl] record-name :name} wanted]
    (case action
      (:create :update)
      (log/call ocean/record-set (assoc (access ctx) :domain domain :type type :name record-name :data data :ttl ttl)
                {:trying (str (name action) " " type " " record-name " " data " (TTL " ttl ")")
                 :found (str type " " record-name " holds " data)})
      :delete
      (doseq [{:keys [id] :as record} records]
        (log/call ocean/record-delete (assoc (access ctx) :domain domain :id id)
                  {:trying (str "delete " (:type record) " " (:name record) " " (:data record) " (record " id ")")
                   :found "deleted"}))
      nil)))

(defn apply-the-changes
  [{:keys [domain changes] :as ctx}]
  (log/step (str "apply the changes to " domain))
  (let [to-do (remove (comp #{:none} :action) changes)]
    (if (empty? to-do)
      (log/say {:so "nothing to apply"})
      (run! (partial apply-one ctx) to-do))
    (assoc ctx :applied (count to-do))))

(defn ^:flow/pause main
  [ctx]
  (-> ctx
      apply-the-changes))
