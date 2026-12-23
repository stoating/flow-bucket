(ns flow-bucket.-core.flow
  "bb flow-run: a whole flow here, as its workflow runs it: start, then its stages in the order their files are
   numbered, each as bb flow runs it. It stops before a stage that publishes: only the workflow runs those."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.-core.stage :as stage]))

(def ^:private flow-name-pattern
  "A flow's name, as its folder is named: checks, mirror, release."
  #"[a-z][a-z0-9-]*")

(def ^:private stage-file-pattern
  "A stage's file, numbered in run order: 01_prepare.clj, capturing 01_prepare."
  #"(\d\d_[a-z0-9_]+)\.clj")

(defn- stage-files
  "The files in the flow's folder, next to _core/ (found from this file, not the classpath, where test/ has
   folders of the same names)."
  [flow-name]
  (let [this-file (io/resource "flow_bucket/_core/flow.clj")]
    (when (and (->> flow-name str (re-matches flow-name-pattern))
               this-file
               (-> this-file .getProtocol (= "file")))
      (let [dir (-> this-file
                    io/file
                    .getParentFile
                    .getParentFile
                    (io/file (str/replace flow-name "-" "_")))]
        (when (.isDirectory dir)
          (.list dir))))))

(defn- stage-base
  [file-name]
  (->> file-name (re-matches stage-file-pattern) second))

(defn- stage-name
  "release, 01_prepare: release/01-prepare."
  [flow-name base]
  (->> (str/replace base "_" "-") (str flow-name "/")))

(defn stages
  "Flow `flow-name`'s stages in run order, from its files: src/flow_bucket/release/01_prepare.clj is
   release/01-prepare."
  [flow-name]
  (->> (stage-files flow-name)
       (keep stage-base)
       sort
       (mapv (partial stage-name flow-name))))

(defn marked?
  "Whether the stage's main carries `marker`: :flow/always (it runs after a stage failed, as the workflow's
   !cancelled() steps), :flow/publishes (it leaves the machine: only the workflow runs it)."
  [stage-name marker]
  (let [found (try (some-> (stage/stage-symbol stage-name) requiring-resolve)
                   (catch Exception _ nil))]
    (-> found meta (get marker) boolean)))

(defn- stays-here?
  "Whether a run here runs the stage: one that publishes is left to the workflow."
  [stage-name]
  (-> stage-name (marked? :flow/publishes) not))

(defn plan
  "{:run the stages a run here runs, in order; :held those it leaves to the workflow}: it stops before the first
   that publishes, and after `until` when given."
  [flow-name until]
  (let [all (stages flow-name)
        upto (if-let [at (and until (some #{until} all))]
               (->> (.indexOf all at) inc (subvec all 0))
               all)
        [to-run held] (split-with stays-here? upto)]
    {:run (vec to-run)
     :held (->> all (drop (count upto)) (concat held) vec)}))

(defn- problem
  [flow-name until]
  (let [all (stages flow-name)]
    (cond
      (empty? all)
      (str "no flow " (pr-str flow-name) ": a flow is a folder of numbered stages, e.g. checks, mirror, release")

      (and until (not-any? #{until} all))
      (str "no stage " until " in the " flow-name " flow; its stages: " (str/join ", " all)))))

(def ^:private nothing-ran
  {:ok false :ran [] :skipped [] :not-run []})

(defn- start-the-run
  "Runs start, which builds the context: the run's first report. {:ok :ran :skipped :not-run}."
  [flow-name config-path path overrides]
  (let [started (stage/run "start" [flow-name config-path] path overrides)]
    {:ok (:ok started) :ran ["start"] :skipped [] :not-run []}))

(defn- skipped?
  "After a stage failed, only those marked :flow/always run."
  [report stage-name]
  (and (-> report :ok not)
       (-> stage-name (marked? :flow/always) not)))

(defn- run-one-stage
  "Runs the stage on the context the one before it wrote, or skips it, and adds it to the report."
  [path report [stage-name stage-args]]
  (if (skipped? report stage-name)
    (update report :skipped conj stage-name)
    (let [result (stage/run stage-name stage-args path)]
      (-> report
          (update :ran conj stage-name)
          (assoc :ok (and (:ok report) (:ok result)))))))

(defn- with-their-args
  "Each stage with its arguments: the first stage takes `args` (the release's version), the others none."
  [stage-names args]
  (map vector stage-names (cons args (repeat []))))

(defn- run-the-stages
  "Runs the stages in order. When start failed, none of them runs: there is no context."
  [report stage-names args path]
  (if (:ok report)
    (reduce (partial run-one-stage path) report (with-their-args stage-names args))
    report))

(defn- listed
  [label stage-names]
  (when (seq stage-names)
    (->> stage-names (str/join ", ") (str label))))

(defn- print-the-summary
  "Prints one line saying how the run went, then gives the report back."
  [{:keys [ok ran skipped not-run] :as report} flow-name]
  (->> [(str "=== the " flow-name " flow " (if ok "is done" "FAILED"))
        (listed "ran " ran)
        (listed "skipped after a failure: " skipped)
        (listed "not run here: " not-run)]
       (remove nil?)
       (str/join "; ")
       println)
  report)

(defn run
  "Runs flow `flow-name` here with the config at `config-path`: start, then each stage on the context the one
   before it wrote, printing as it goes. After a stage failed, only those marked :flow/always run. Options: :args
   (the first stage's, e.g. the version), :until (the last stage to run), :context (the context file;
   target/flow/context.edn), :overrides (EDN text over the config). {:ok :ran :skipped :not-run}."
  [flow-name config-path & {:keys [args until context overrides]}]
  (if-let [why (problem flow-name until)]
    (do (println why)
        nothing-ran)
    (let [path (or context stage/default-path)
          {stage-names :run held :held} (plan flow-name until)]
      (-> (start-the-run flow-name config-path path overrides)
          (run-the-stages stage-names args path)
          (assoc :not-run held)
          (print-the-summary flow-name)))))

(defn -main
  "bb flow-run <flow> <config> [the first stage's args] [--until stage] [--context path] [--overrides edn];
   exits 1 when a stage failed."
  [& command-line]
  (let [{:keys [path overrides until] [flow-name config-path & args] :args} (stage/arguments command-line)]
    (if (nil? config-path)
      (do (println "usage: bb flow-run <flow> <config> [args] [--until stage]   e.g. bb flow-run checks .github/flow/checks.edn, bb flow-run release .github/flow/release.edn 0.2.0")
          (System/exit 2))
      (when-not (-> (run flow-name config-path :args args :until until :context path :overrides overrides) :ok)
        (System/exit 1)))))
