(ns flow-bucket.-core.stage
  "bb flow <stage>: reads the context, runs the stage on it, writes it back. A stage is a function of the context
   (and its arguments) returning the new one; when it throws, it failed, and the context it was given is handed on."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [flow-bucket.-core.context :as context]
            [flow-bucket.-core.tracing :as tracing]
            [flow-bucket.log :as log]
            [fun-bucket.-base.input.core :as input]
            [fun-bucket.github.core :as github]))

(def ^:private flow-separator
  "Between a stage's flow and its file: release/01-prepare."
  #"/")

(def default-path "target/flow/context.edn")

(defn start
  "The first stage: flow `flow-name`'s defaults (config/<flow>.edn), with the config at `config-path` over them,
   become the context."
  [_ flow-name config-path]
  (let [defaults (context/defaults flow-name)
        config (context/read-file config-path)]
    (log/say {:trying (str "the " flow-name " flow's defaults (flow-bucket's config/" flow-name ".edn), with "
                           config-path " over them")
              :found (str config-path " sets " (log/listed (keys config)) "; every other key keeps its default")
              :so "the whole context is written to the context file after each stage"})
    (-> defaults
        (context/deep-merge config)
        (assoc :flow {:name flow-name
                      :config config-path
                      :run (log/call github/run-info {} {})
                      :stages []}))))

(defn stage-symbol
  "The function `stage-name` names: release/01-prepare is the main of flow-bucket.release.01-prepare (the file
   src/flow_bucket/release/01_prepare.clj); my.ns/f is itself."
  [stage-name]
  (let [[flow step] (str/split stage-name flow-separator 2)]
    (when (and (seq flow) (seq step))
      (if (str/includes? flow ".")
        (symbol flow step)
        (-> (str "flow-bucket." flow "." step)
            (symbol "main"))))))

(defn- no-stage!
  [stage-name why]
  (-> (str "no stage " stage-name why)
      (ex-info {})
      throw))

(defn- stage-var
  "The var `stage-name` names, its namespace loaded; nil when it has none."
  [stage-name]
  (try
    (some-> (stage-symbol stage-name) requiring-resolve)
    (catch Exception e
      (no-stage! stage-name (str ": " (ex-message e))))))

(defn stage-fn
  "The function `stage-name` names: start, or a stage's main."
  [stage-name]
  (if (= "start" stage-name)
    start
    (let [found (stage-var stage-name)]
      (when-not (and found (fn? @found))
        (no-stage! stage-name "; a stage is start or flow/stage, e.g. checks/01-run"))
      @found)))

(defn- logging-mode
  "The context's :logging: :standard (the default), :traced or :full."
  [ctx]
  (let [mode (get ctx :logging :standard)]
    (when-not (contains? tracing/modes mode)
      (throw (ex-info (str ":logging must be :standard, :traced or :full (debug), not " (pr-str mode)) {})))
    mode))

(defn- called
  "The stage called: start and :standard plainly; :traced and :full through the stage's var, traced."
  [f stage-var ctx args]
  (let [mode (if stage-var (logging-mode ctx) :standard)]
    (if (= :standard mode)
      (apply f ctx args)
      (tracing/traced-call mode stage-var ctx args))))

(defn- ran
  "What the stage made of the context: {:context the new one} or, when it threw, {:context the one it was given
   :problem why}. An exception that isn't a step stopping (ex-info) is a mistake in the code: its trace is printed."
  [f stage-var ctx args]
  (try
    {:context (called f stage-var ctx args)}
    (catch clojure.lang.ExceptionInfo e
      {:context ctx :problem (ex-message e)})
    (catch Exception e
      (.printStackTrace e)
      {:context ctx :problem (str (-> e class .getName) ": " (ex-message e))})))

(defn- seconds-since
  [started]
  (-> (System/nanoTime)
      (- started)
      (/ 1e8)
      Math/round
      (/ 10.0)))

(defn- github-outputs!
  "On GitHub Actions, the context as the step's outputs: `context` in JSON, for the YAML steps after it, and
   `context-edn` (one line), for a later job to continue from."
  [ctx]
  (when (input/environment "GITHUB_OUTPUT")
    (log/call github/set-output {:outputs {:context (json/write-str ctx :escape-slash false)
                                           :context-edn (binding [*print-namespace-maps* false] (pr-str ctx))}}
              {})))

(defn- print-the-start
  [stage-name args]
  (->> (cons stage-name args)
       (str/join " ")
       (str "=== ")
       println))

(defn- read-what-it-needs
  "What the stage needs before it runs: {:before the context it starts from, :f its function, :overrides}. When
   one of them can't be read: {:problem why}."
  [stage-name path overrides]
  (try
    {:before (if (= "start" stage-name) {} (context/read-file path))
     :f (stage-fn stage-name)
     :var (when-not (= "start" stage-name) (stage-var stage-name))
     :overrides (context/read-overrides overrides)}
    (catch clojure.lang.ExceptionInfo e
      {:problem (ex-message e)})))

(def ^:private spill-prefix
  "What bucket puts before a failed call's errors when log/spill stops a step: spill: the bucket failed: ..."
  #"^spill: the bucket failed: ")

(defn- why
  "A stage's problem as the summary's \"   why: ...\" line, without bucket's spill prefix."
  [problem]
  (->> (str/replace (str problem) spill-prefix "")
       (str "   why: ")))

(defn- could-not-start
  "The stage never ran: nothing is written."
  [stage-name problem]
  (->> (why problem)
       (str "=== " stage-name ": FAILED\n")
       println)
  {:ok false :problem problem})

(defn- run-the-stage
  "Adds what the stage made of the context (:context, :problem), whether it passed and how long it took."
  [{:keys [f before args started] :as stage-run}]
  (let [{:keys [problem] :as outcome} (ran f (:var stage-run) before args)]
    (-> stage-run
        (merge outcome)
        (assoc :ok (nil? problem)
               :seconds (seconds-since started)))))

(defn- record
  "The stage's entry in the context's [:flow :stages]."
  [{:keys [stage-name args ok seconds problem]}]
  (let [job (input/environment "GITHUB_JOB")]
    (cond-> {:stage stage-name :args (vec args) :ok ok :seconds seconds}
      job (assoc :job job)
      problem (assoc :problem problem))))

(defn- hand-on-the-context
  "Adds :after, the context handed on: what the stage made of it, the overrides over that, and its record."
  [{:keys [context overrides] :as stage-run}]
  (->> (-> context
           (context/deep-merge overrides)
           (update-in [:flow :stages] (fnil conj []) (record stage-run)))
       (assoc stage-run :after)))

(defn- write-the-context
  [{:keys [after path] :as stage-run}]
  (context/write-file after path)
  (github-outputs! after)
  stage-run)

(defn- print-what-changed
  "What the stage set in the context, as data. Not for start: it made the whole context, and said where from."
  [{:keys [stage-name before context overrides] :as stage-run}]
  (let [changed (context/changes (dissoc before :flow) (dissoc context :flow))]
    (when (seq overrides)
      (log/say {:found (str "--overrides, put over what the stage made: " (pr-str overrides))}))
    (when (and (seq changed) (not= "start" stage-name))
      (log/note {:set changed})))
  stage-run)

(defn- print-the-end
  [{:keys [stage-name ok seconds problem] :as stage-run}]
  (->> (if ok
         (str ": done in " seconds "s")
         (str ": FAILED in " seconds "s\n" (why problem)))
       (str "=== " stage-name)
       println)
  stage-run)

(defn- outcome
  [{:keys [ok after problem]}]
  {:ok ok :context after :problem problem})

(defn run
  "Runs `stage-name` with `args` on the context at `path`, `overrides` (EDN text) over what it returns, and writes
   it back there. {:ok :context :problem}. When the context, the stage or the overrides can't be read, nothing is
   written."
  ([stage-name args path]
   (run stage-name args path nil))
  ([stage-name args path overrides]
   (print-the-start stage-name args)
   (let [started (System/nanoTime)
         needs (read-what-it-needs stage-name path overrides)]
     (if-let [problem (:problem needs)]
       (could-not-start stage-name problem)
       (-> needs
           (assoc :stage-name stage-name :args args :path path :started started)
           run-the-stage
           hand-on-the-context
           write-the-context
           print-what-changed
           print-the-end
           outcome)))))

(defn arguments
  "The command line's options (--context, --overrides, --until, --from) and the rest, its arguments."
  [args]
  (loop [left args, options {:path default-path :args []}]
    (cond
      (empty? left)                    options
      (= "--context" (first left))     (recur (drop 2 left) (assoc options :path (second left)))
      (= "--until" (first left))       (recur (drop 2 left) (assoc options :until (second left)))
      (= "--from" (first left))        (recur (drop 2 left) (assoc options :from (second left)))
      (= "--overrides" (first left))   (recur (drop 2 left) (assoc options :overrides (second left)))
      :else                            (recur (rest left) (update options :args conj (first left))))))

(defn -main
  "bb flow <stage> [args] [--context path] [--overrides edn]: runs the stage; exits 1 when it failed."
  [& args]
  (let [{:keys [path overrides] [stage-name & stage-args] :args} (arguments args)]
    (if (nil? stage-name)
      (do (println "usage: bb flow <stage> [args] [--context path]   e.g. bb flow start checks .github/flow/checks.edn, bb flow checks/01-run")
          (System/exit 2))
      (when-not (-> (run stage-name stage-args path overrides) :ok)
        (System/exit 1)))))
