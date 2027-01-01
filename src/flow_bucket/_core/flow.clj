(ns flow-bucket.-core.flow
  "bb flow-run: a whole flow here, as its workflow runs it: start, then its stages in the order their files are
   numbered, each as bb flow runs it. It stops before a stage that publishes: only the workflow runs those. It
   pauses before a stage marked :flow/pause (one that erases or changes something outside), which a second run
   begins at with --from, on the context the first one left."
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
   !cancelled() steps), :flow/publishes (it leaves the machine: only the workflow runs it), :flow/pause (a run
   here stops before it, to be looked at first; a run --from it goes on)."
  [stage-name marker]
  (let [found (try (some-> (stage/stage-symbol stage-name) requiring-resolve)
                   (catch Exception _ nil))]
    (-> found meta (get marker) boolean)))

(defn- stays-here?
  "Whether a run here runs the stage: one that publishes is left to the workflow."
  [stage-name]
  (-> stage-name (marked? :flow/publishes) not))

(defn- goes-on?
  "Whether a run here goes on into the stage: not one that publishes, nor one to pause before."
  [stage-name]
  (and (stays-here? stage-name)
       (-> stage-name (marked? :flow/pause) not)))

(defn plan
  "{:run the stages a run here runs, in order; :held those it leaves (to the workflow, or to a run --from the
   stage it paused before)}: it begins at `from` when given (going on into it even when it pauses), stops before
   the first that publishes or pauses, and after `until` when given."
  [flow-name until from]
  (let [all (stages flow-name)
        begin (if-let [at (and from (some #{from} all))]
                (.indexOf all at)
                0)
        end (if-let [at (and until (some #{until} all))]
              (inc (.indexOf all at))
              (count all))
        upto (subvec all begin (max begin end))
        [first-stage & others] upto
        [to-run held] (if (and from first-stage (stays-here? first-stage))
                        (let [[more held] (split-with goes-on? others)]
                          [(cons first-stage more) held])
                        (split-with goes-on? upto))]
    {:run (vec to-run)
     :held (->> all (drop end) (concat held) vec)}))

(defn- problem
  [flow-name until from overrides]
  (let [all (stages flow-name)]
    (cond
      (empty? all)
      (str "no flow " (pr-str flow-name) ": a flow is a folder of numbered stages, e.g. checks, mirror, release")

      (and until (not-any? #{until} all))
      (str "no stage " until " in the " flow-name " flow; its stages: " (str/join ", " all))

      (and from (not-any? #{from} all))
      (str "no stage " from " in the " flow-name " flow; its stages: " (str/join ", " all))

      (and from until (< (.indexOf all until) (.indexOf all from)))
      (str until " comes before " from)

      (and from overrides)
      "--overrides goes to start, which a run --from doesn't run: run start again, or edit the context")))

(def ^:private nothing-ran
  {:ok false :ran [] :skipped [] :not-run []})

(defn- start-the-run
  "Runs start, which builds the context: the run's first report. {:ok :ran :skipped :not-run}. A run --from a
   stage goes on from the context an earlier run left: start doesn't run."
  [flow-name config-path path overrides from]
  (if from
    {:ok true :ran [] :skipped [] :not-run []}
    (let [started (stage/run "start" [flow-name config-path] path overrides)]
      (cond-> {:ok (:ok started) :ran ["start"] :skipped [] :not-run []}
        (not (:ok started)) (assoc :failed "start")))))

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
      (cond-> (-> report
                  (update :ran conj stage-name)
                  (assoc :ok (and (:ok report) (:ok result))))
        (and (not (:ok result)) (not (:failed report))) (assoc :failed stage-name)))))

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
  "A line of the summary, under its first: \"   ran: start, checks/01-run\"."
  [label stage-names]
  (when (seq stage-names)
    (->> stage-names (str/join ", ") (str "   " label))))

(defn- paused-before
  "The stage a run that went well stopped at to pause, when it did."
  [{:keys [ok not-run]}]
  (let [next-stage (first not-run)]
    (when (and ok next-stage (marked? next-stage :flow/pause))
      next-stage)))

(defn- how-it-went
  [report]
  (let [paused (paused-before report)]
    (cond
      (not (:ok report)) "FAILED"
      paused (str "paused before " paused)
      (seq (:not-run report)) "stopped here"
      :else "is done")))

(defn- what-next
  "The summary's last line: what the person running the flow can do now."
  [{:keys [ok failed not-run] :as report} flow-name]
  (let [paused (paused-before report)]
    (cond
      paused (str "   so: look at what it did, then go on with bb flow-run " flow-name " --from " paused)
      (= "start" failed) "   so: fix the config, then run it again"
      (not ok) (str "   so: " failed " failed (why: above); once that is fixed, go on with bb flow-run "
                    flow-name " --from " failed)
      (seq not-run) (str "   so: go on with bb flow-run " flow-name " --from " (first not-run)
                         (when (marked? (first not-run) :flow/publishes) " (it publishes: only the workflow runs it)"))
      :else nil)))

(defn- print-the-summary
  "Prints how the run went, what ran and didn't, and what to do next; then gives the report back (without
   :failed, which only the summary uses)."
  [{:keys [ran skipped not-run] :as report} flow-name]
  (->> [(str "=== the " flow-name " flow " (how-it-went report))
        (listed "ran: " ran)
        (listed "skipped after a failure: " skipped)
        (listed "not run (yet): " not-run)
        (what-next report flow-name)]
       (remove nil?)
       (str/join "\n")
       println)
  (dissoc report :failed))

(defn- with-what-never-ran
  "Adds :not-run: the stages of the plan that neither ran nor were skipped (start failed), then those held."
  [{:keys [ran skipped] :as report} stage-names held]
  (let [done (set (concat ran skipped))]
    (->> held
         (concat (remove done stage-names))
         vec
         (assoc report :not-run))))

(defn run
  "Runs flow `flow-name` here with the config at `config-path`: start, then each stage on the context the one
   before it wrote, printing as it goes. After a stage failed, only those marked :flow/always run. Options: :args
   (the first stage's, e.g. the version), :until (the last stage to run), :from (begin at this stage, on the
   context an earlier run left, without start: after a pause), :context (the context file;
   target/flow/context.edn), :overrides (EDN text over the config). {:ok :ran :skipped :not-run}."
  [flow-name config-path & {:keys [args until from context overrides]}]
  (if-let [why (problem flow-name until from overrides)]
    (do (println why)
        nothing-ran)
    (let [path (or context stage/default-path)
          {stage-names :run held :held} (plan flow-name until from)]
      (-> (start-the-run flow-name config-path path overrides from)
          (run-the-stages stage-names args path)
          (with-what-never-ran stage-names held)
          (print-the-summary flow-name)))))

(defn -main
  "bb flow-run <flow> <config> [the first stage's args] [--until stage] [--context path] [--overrides edn], or
   bb flow-run <flow> --from <stage> [its args] [--until stage] [--context path]; exits 1 when a stage failed."
  [& command-line]
  (let [{:keys [path overrides until from] [flow-name & more] :args} (stage/arguments command-line)
        [config-path & args] (if from (cons nil more) more)]
    (if (or (nil? flow-name) (and (nil? from) (nil? config-path)))
      (do (println "usage: bb flow-run <flow> <config> [args] [--until stage], or bb flow-run <flow> --from <stage> [args]   e.g. bb flow-run checks .github/flow/checks.edn, bb flow-run release .github/flow/release.edn 0.2.0")
          (System/exit 2))
      (when-not (-> (run flow-name config-path :args args :until until :from from :context path
                         :overrides overrides)
                    :ok)
        (System/exit 1)))))
