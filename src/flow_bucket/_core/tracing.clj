(ns flow-bucket.-core.tracing
  "How a stage runs when the context's :logging is :traced or :full: its step functions and the fun-bucket
   functions they call show as --> and <-- lines, nested, with the step's sentences and each call's own entries
   inside, printed as they happen. :traced shows only those lines; :full (debug) adds each call's args: and
   returning:, cut short, as fb --trace does. Public functions only, either way. :standard isn't traced at all."
  (:require [bucket :as b]
            [bucket.log :as bucket-log]
            [bucket.record :as record]
            [bucket.spouts :as spouts]
            [clojure.string :as str]
            [flow-bucket.log :as log]))

(def modes
  "The :logging a flow's config can ask for."
  #{:standard :traced :full})

(def ^:private types-pattern
  "A namespace of types, read when a namespace loads, never called in a run: fun-bucket.nix.impl.types."
  #"\.types(\.core)?$")

(def ^:private full-limits
  "How much of each args: and returning: line :full prints."
  {:args {:max-lines 8}
   :return {:max-depth 3 :max-lines 4}})

(defn- fun-bucket?
  [a-namespace]
  (let [namespace-name (str (ns-name a-namespace))]
    (and (str/starts-with? namespace-name "fun-bucket.")
         (not (re-find types-pattern namespace-name)))))

(defn- fun-bucket-requires
  [a-namespace]
  (->> (ns-aliases a-namespace)
       vals
       (filter fun-bucket?)))

(defn- namespaces
  "The stage's namespace and the fun-bucket namespaces it reaches, through what each requires."
  [stage-namespace]
  (loop [found #{stage-namespace}
         pending (fun-bucket-requires stage-namespace)]
    (if (empty? pending)
      (sort-by str found)
      (let [new-ones (remove found pending)]
        (recur (into found new-ones)
               (mapcat fun-bucket-requires new-ones))))))

(defn- traceable?
  "Public functions not marked {:trace :detail} (or false), as fb --trace picks them."
  [a-var]
  (let [{:keys [macro trace private]} (meta a-var)]
    (and (fn? @a-var)
         (not macro)
         (not private)
         (not (false? trace))
         (not= :detail trace))))

(defn traced-vars
  "The functions a stage in `stage-namespace` traces."
  [stage-namespace]
  (->> (namespaces stage-namespace)
       (mapcat (comp vals ns-interns))
       (filter traceable?)
       (sort-by str)))

(defn- record-fn
  "What is recorded of each call: in :traced, only that it was made (--> and <--); in :full, its args and value."
  [mode]
  (let [values? (= :full mode)]
    (record/standard :args? values? :return? values?)))

(defn- show
  "Prints one entry of the trace as it is recorded, args and returns cut short."
  [entry]
  (-> (b/grab nil :logs [entry])
      (spouts/spill :stdout [:logs] :log-fn (bucket-log/standard :limits full-limits))))

(defn- call-through
  "Calls the stage through its var, so the traced function is the one called."
  [stage-var ctx args]
  (apply stage-var ctx args))

(defn traced-call
  "Calls the stage's var with `ctx` and `args`, traced in `mode` (:traced or :full): its steps, the fun-bucket
   calls they make and what they log are printed as they happen. Gives what the stage gave; an exception
   propagates (a step stopping the stage)."
  [mode stage-var ctx args]
  (let [stage-namespace (-> stage-var meta :ns)]
    (binding [log/*traced* true]
      (-> (b/with-tracing (traced-vars stage-namespace)
            (partial b/fill {:record-fn (record-fn mode)
                             :stream-fn show
                             :throw-if any?}
                     call-through stage-var ctx args))
          :value))))
