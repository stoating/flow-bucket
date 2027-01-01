(ns flow-bucket.dns.01-plan
  "Stage 1 of the dns flow: check the config, read the domain's records, and work out what each record in the
   config needs: created, updated, deleted, or nothing. Changes nothing."
  (:require [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.digitalocean.core :as ocean]))

(def ^:private domain-pattern
  #"([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}")

(defn- filled-string?
  [x]
  (and (string? x) (-> x str/blank? not)))

(defn- record-problems
  [i {:keys [type data ttl absent] record-name :name}]
  (let [which (str "record " (inc i) " (" type " " record-name ")")]
    (concat
     (when-not (and (filled-string? type) (= type (str/upper-case type)))
       [(str which ": :type must be a record type in capitals, e.g. \"A\"")])
     (when-not (filled-string? record-name)
       [(str which ": :name must be the record's name, or \"@\" for the domain itself")])
     (when-not (or absent (filled-string? data))
       [(str which ": :data must be its value (or :absent true, for a record that must go)")])
     (when-not (or (nil? ttl) (pos-int? ttl))
       [(str which ": :ttl must be whole seconds")])
     (when-not (or (nil? absent) (boolean? absent))
       [(str which ": :absent must be true or false")]))))

(defn- config-problems
  [{:keys [domain records ttl]}]
  (concat
   (when-not (and (string? domain) (re-matches domain-pattern domain))
     [":domain must be the domain, e.g. \"example.com\""])
   (when-not (and (vector? records) (seq records) (every? map? records))
     [":records must be a vector of the records the domain should hold"])
   (when (vector? records)
     (apply concat (map-indexed record-problems (filter map? records))))
   (when-not (pos-int? ttl)
     [":ttl must be whole seconds"])))

(defn check-the-config
  [{:keys [domain records] :as ctx}]
  (log/step "check the dns config")
  (when-let [problems (seq (config-problems ctx))]
    (throw (ex-info (str/join "\n" problems) {})))
  (log/say {:found (str (count records) " records for " domain " in the config")})
  ctx)

(defn- access
  [{:keys [credential-source]}]
  (if credential-source {:credential-source credential-source} {}))

(defn- line
  [{:keys [type data ttl] record-name :name}]
  (str type " " record-name (when data (str " " data)) (when ttl (str " (TTL " ttl ")"))))

(defn change
  "What `wanted` (a record of the config) needs, given `existing` (the domain's records) and the `default-ttl`:
   {:action :create|:update|:delete|:none|:conflict, :wanted, :records (the existing ones it concerns)}."
  [existing default-ttl {:keys [type data absent] record-name :name :as wanted}]
  (let [same-name (filterv #(and (= type (:type %)) (= record-name (:name %))) existing)
        wanted (cond-> wanted (not absent) (update :ttl #(or % default-ttl)))]
    (if absent
      (let [gone (if data (filterv #(= data (:data %)) same-name) same-name)]
        {:action (if (seq gone) :delete :none) :wanted wanted :records gone})
      (case (count same-name)
        0 {:action :create :wanted wanted :records []}
        1 (let [[record] same-name]
            {:action (if (and (= data (:data record)) (= (:ttl wanted) (:ttl record))) :none :update)
             :wanted wanted :records same-name})
        {:action :conflict :wanted wanted :records same-name}))))

(defn- change-line
  [{:keys [action wanted records]}]
  (case action
    :create (str "create " (line wanted))
    :update (str "update " (line wanted) " (is " (str/join ", " (map line records)) ")")
    :delete (str "delete " (str/join ", " (map line records)))
    :none (str "nothing for " (line wanted) (if (:absent wanted) " (not there)" " (already so)"))
    :conflict (str (count records) " records are " (:type wanted) " " (:name wanted) ": " (str/join ", " (map line records)))))

(defn work-out-the-changes
  [{:keys [domain records ttl] :as ctx}]
  (log/step (str "read " domain "'s records and work out the changes"))
  (let [existing (log/call ocean/records (assoc (access ctx) :domain domain)
                           {:trying (str "list " domain "'s records")
                            :found (fn [found] (str (count found) " records"))})
        changes (mapv (partial change existing ttl) records)
        conflicts (filter (comp #{:conflict} :action) changes)
        to-do (remove (comp #{:none} :action) changes)]
    (log/say {:found (mapv change-line changes)})
    (when (seq conflicts)
      (throw (ex-info (str "more than one record where the config names one; delete the extra ones (or list each "
                           "with :absent true), then run this again:\n"
                           (str/join "\n" (map change-line conflicts)))
                      {})))
    (log/say {:so (if (seq to-do)
                    (str (count to-do) " changes to apply next")
                    (str domain " already holds what the config says: nothing to apply"))})
    (assoc ctx :changes changes)))

(defn main
  [ctx]
  (-> ctx
      check-the-config
      work-out-the-changes))
