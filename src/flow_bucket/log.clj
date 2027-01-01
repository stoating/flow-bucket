(ns flow-bucket.log
  "What a flow prints, for the person running it to read: each step's name as it starts, then, for each fun-bucket
   call, what the step tries, what it found and what it does about it, as log entries in the call's own bucket,
   around what the call logged. spill prints them (bucket's format).

   (log/call ocean/droplets {:name host}                 ; the call and its options
             {:trying (str \"look for a droplet named \" host)
              :found (partial droplets-found host)       ; a sentence from the value
              :so \"adopting it\"})                        ; => the droplets, printed, or a throw when it failed

   (log/say {:found \"no secrets file\" :so \"nothing to re-encrypt\"})   ; sentences about no call

   With :logging :traced or :full the runner traces the stage (flow-bucket.-core.tracing), and binds *traced*:
   then the sentences are printed, so the trace puts them under the step they belong to, and a call's own entries
   come from the trace, under its --> line."
  (:require [bucket :as b]
            [bucket.log :as log]
            [bucket.spouts :as spouts]
            [clojure.string :as str]))

(def ^:dynamic *traced*
  "True while the runner traces the stage (:logging :traced or :full): it records every call and what it logged,
   and what is printed, in order."
  false)

(defn step
  "Prints the step starting: \"-- look at the repository\"."
  [step-name]
  (->> step-name
       (str "-- ")
       println))

(defn- came-back?
  "Whether there is something to talk about: the bucket didn't fail, or failed still holding a value worth describing
   (checks/run fails with every check's result). A failed bucket holding nil or false (checks/report: not every
   check passed) has none."
  [bucket]
  (or (not (b/failed? bucket))
      (boolean (:value bucket))))

(defn- text-of
  "A sentence's text: a string as it is, a function called with the bucket's value (nil: no sentence)."
  [value sentence]
  (if (fn? sentence)
    (sentence value)
    sentence))

(defn- as-list
  "A sentence, or a vector of them, as a list."
  [sentences]
  (cond
    (nil? sentences) []
    (vector? sentences) sentences
    :else [sentences]))

(defn- logged-one
  [label bucket sentence]
  (if-let [text (when (came-back? bucket)
                  (text-of (:value bucket) sentence))]
    (log/info bucket (str label text))
    bucket))

(defn- logged
  "`bucket` with an entry \"<label><text>\" for each of `sentences` (a sentence or a vector of them)."
  [bucket label sentences]
  (reduce (partial logged-one label) bucket (as-list sentences)))

(defn- call-with
  [f options _value]
  (f options))

(defn- spill-it
  "Prints what the bucket logged and its errors, and gives its value; throws when it failed, unless `keep-going`."
  [bucket keep-going]
  (if keep-going
    (spouts/spill bucket :stdout [:logs :errors])
    (spouts/spill bucket :stdout [:logs :errors] :throw-fn (spouts/throw-when :error))))

(defn- print-one
  [label value sentence]
  (when-let [text (text-of value sentence)]
    (println (str label text))))

(defn- printed
  "Prints \"<label><text>\" for each of `sentences`: in a traced stage, the trace records it under the step."
  [label value sentences]
  (run! (partial print-one label value) (as-list sentences)))

(defn- traced-call
  "call in a traced stage: the trace records the call (f is traced) and what it logged; the sentences are printed
   around it, and only the errors are spilled, to throw."
  [f options {:keys [trying found so keep-going]}]
  (printed "trying: " nil trying)
  (let [bucket (f options)]
    (when (came-back? bucket)
      (printed "found: " (:value bucket) found)
      (printed "so: " (:value bucket) so))
    (if keep-going
      (spouts/spill bucket :stdout [:errors])
      (spouts/spill bucket :stdout [:errors] :throw-fn (spouts/throw-when :error)))))

(defn call
  "Calls fun-bucket's `f` with its `options` (a map; {} for none), with the step's sentences in its bucket: :trying
   before the call's own entries, :found and :so after them. Each is a string, a function of the call's value
   giving one (nil for none), or a vector of those for several lines; :found and :so are left out when the call
   failed, unless its bucket still holds a value. Then prints it all and gives the value; a failed call throws,
   unless :keep-going (checks/run: its results are the value, failed or not)."
  [f options {:keys [trying found so keep-going] :as sentences}]
  (if *traced*
    (traced-call f options sentences)
    (-> (b/grab nil)
        (logged "trying: " trying)
        (b/pass (partial call-with f options))
        (logged "found: " found)
        (logged "so: " so)
        (spill-it keep-going))))

(defn say
  "Prints sentences about no call (what a config check found, a decision after a check): {:trying :found :so},
   each a string or a vector of them. Gives nil."
  [{:keys [trying found so]}]
  (if *traced*
    (do (printed "trying: " nil trying)
        (printed "found: " nil found)
        (printed "so: " nil so))
    (-> (b/grab nil)
        (logged "trying: " trying)
        (logged "found: " found)
        (logged "so: " so)
        (spill-it false)))
  nil)

(defn- word
  [item]
  (if (keyword? item)
    (name item)
    (str item)))

(defn listed
  "`items` as a sentence's list: \"a, b and c\" (or with `conjunction`: \"a or b\"); \"none\" when there are
   none. Keywords lose their colon."
  ([items]
   (listed items "and"))
  ([items conjunction]
   (let [words (map word items)]
     (case (count words)
       0 "none"
       1 (first words)
       (str (str/join ", " (butlast words)) " " conjunction " " (last words))))))

(defn note
  "Prints `data`: what a step found or did, when the data itself is worth showing (a config, a diff's files)."
  [data]
  (-> (b/grab nil)
      (log/log data)
      (spouts/spill :stdout [:logs]))
  nil)
