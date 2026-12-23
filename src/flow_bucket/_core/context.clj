(ns flow-bucket.-core.context
  "The context: a map in an .edn file, handed from stage to stage."
  (:require [bucket.spouts :as spouts]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [fun-bucket.files.core :as files]))

(def ^:private flow-name-pattern
  "A flow's name, as its config/ file is named: checks for config/checks.edn."
  #"[a-z0-9-]+")

(defn deep-merge
  "`over` on top of `under`: maps merged key by key, any other value taken from `over`."
  [under over]
  (if (and (map? under) (map? over))
    (merge-with deep-merge under over)
    over))

(defn read-file
  [path]
  (let [ctx (-> (files/read-edn :path path)
                (spouts/spill :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))]
    (when-not (map? ctx)
      (-> (str path " holds no map: a context is a map")
          (ex-info {})
          throw))
    ctx))

(defn defaults
  "Flow `flow-name`'s defaults: config/_core.edn, with the flow's own config/<flow-name>.edn over it."
  [flow-name]
  (when-not (and (string? flow-name)
                 (re-matches flow-name-pattern flow-name)
                 (-> (str flow-name ".edn")
                     io/resource))
    (-> (str "no flow " (pr-str flow-name) ": flow-bucket has no config/" flow-name ".edn")
        (ex-info {})
        throw))
  (deep-merge (-> "_core.edn" io/resource slurp edn/read-string)
              (-> (str flow-name ".edn") io/resource slurp edn/read-string)))

(defn read-overrides
  "The overrides in EDN `text`, a map; nil or blank: none."
  [text]
  (if (str/blank? text)
    {}
    (let [overrides (try (edn/read-string text) (catch Exception _ nil))]
      (when-not (map? overrides)
        (-> (str "the overrides are not an EDN map: " (pr-str text))
            (ex-info {})
            throw))
      overrides)))

(defn write-file
  [ctx path]
  (let [text (binding [*print-namespace-maps* false]
               (with-out-str (pprint/pprint ctx)))]
    (io/make-parents path)
    (spit path text)))

(defn- unchanged?
  [before [k v]]
  (= v (get before k)))

(defn changes
  "The keys of `after` that are new or changed since `before`, with their new values."
  [before after]
  (->> after
       (remove (partial unchanged? before))
       (into (sorted-map))))
