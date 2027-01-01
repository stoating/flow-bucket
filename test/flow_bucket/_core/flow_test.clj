(ns flow-bucket.-core.flow-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.-core.context :as context]
            [flow-bucket.-core.flow :as flow]
            [flow-bucket.helpers.temp :refer [quietly temp-path]]))

(deftest stages
  (testing "standard: a flow's numbered files, in order"
    (is (= ["checks/01-run" "checks/02-report"] (flow/stages "checks")))
    (is (= ["mirror/01-prepare" "mirror/02-copy" "mirror/03-commit" "mirror/04-push"] (flow/stages "mirror")))
    (is (= ["release/01-prepare" "release/02-bump" "release/03-run-checks" "release/04-report-checks"
            "release/05-commit" "release/06-push"]
           (flow/stages "release"))))
  (testing "edge: no such flow, or not a flow's name"
    (is (= [] (flow/stages "nope")))
    (is (= [] (flow/stages "../src")))
    (is (= [] (flow/stages "_core")))))

(deftest marked?
  (is (flow/marked? "checks/02-report" :flow/always))
  (is (flow/marked? "release/04-report-checks" :flow/always))
  (is (flow/marked? "mirror/04-push" :flow/publishes))
  (is (flow/marked? "release/06-push" :flow/publishes))
  (is (flow/marked? "nixos-provision/06-dns" :flow/pause))
  (is (not (flow/marked? "checks/01-run" :flow/always)))
  (is (not (flow/marked? "nope/01-x" :flow/always)) "edge: a stage that isn't there"))

(deftest plan
  (testing "standard: up to the first stage that publishes"
    (is (= {:run ["mirror/01-prepare" "mirror/02-copy" "mirror/03-commit"] :held ["mirror/04-push"]}
           (flow/plan "mirror" nil nil)))
    (is (= ["release/06-push"] (:held (flow/plan "release" nil nil))))
    (is (= {:run ["checks/01-run" "checks/02-report"] :held []} (flow/plan "checks" nil nil))))
  (testing "standard: until a stage"
    (is (= {:run ["release/01-prepare" "release/02-bump"]
            :held ["release/03-run-checks" "release/04-report-checks" "release/05-commit" "release/06-push"]}
           (flow/plan "release" "release/02-bump" nil))))
  (testing "standard: it pauses before a stage marked :flow/pause"
    (is (= {:run ["nixos-provision/01-plan" "nixos-provision/02-droplet" "nixos-provision/03-host-key"
                  "nixos-provision/04-host-config" "nixos-provision/05-check"]
            :held ["nixos-provision/06-dns" "nixos-provision/07-install" "nixos-provision/08-verify"
                   "nixos-provision/09-shrink" "nixos-provision/10-finish"]}
           (flow/plan "nixos-provision" nil nil))))
  (testing "standard: a run --from the paused stage goes on into it, to the end"
    (is (= {:run ["nixos-provision/06-dns" "nixos-provision/07-install" "nixos-provision/08-verify"
                  "nixos-provision/09-shrink" "nixos-provision/10-finish"]
            :held []}
           (flow/plan "nixos-provision" nil "nixos-provision/06-dns"))))
  (testing "edge: --from and --until together"
    (is (= {:run ["nixos-provision/07-install" "nixos-provision/08-verify"]
            :held ["nixos-provision/09-shrink" "nixos-provision/10-finish"]}
           (flow/plan "nixos-provision" "nixos-provision/08-verify" "nixos-provision/07-install"))))
  (testing "edge: --from still stops before a stage that publishes"
    (is (= {:run ["mirror/02-copy" "mirror/03-commit"] :held ["mirror/04-push"]}
           (flow/plan "mirror" nil "mirror/02-copy")))))

(defn- action-stages
  "The stages flow `flow-name`'s actions run, each action's in its order, the actions in their folders' order."
  [flow-name]
  (->> (.listFiles (io/file ".github/actions" flow-name))
       (sort-by (fn [dir] (.getName dir)))
       (map (fn [dir]
              (->> (slurp (io/file dir "action.yml"))
                   (re-seq #"(?m)^\s+stage: (\S+)")
                   (mapv second))))))

(deftest the-actions-agree
  (doseq [flow-name ["checks" "mirror" "nixos-deploy" "nixos-provision" "release"]]
    (let [files (flow/stages flow-name)
          in-actions (action-stages flow-name)]
      (testing flow-name
        (is (= (set files) (set (apply concat in-actions))) "every stage is in an action, and only these")
        (doseq [names in-actions]
          (is (= names (filterv (set names) files)) "an action runs its stages in the files' order"))))))

(defn- checks-config
  [checks]
  (let [path (temp-path "checks.edn")]
    (spit path (pr-str {:checks checks}))
    path))

(deftest run
  (testing "standard: start, then every stage, each on the context the one before wrote, printing as it goes"
    (let [context (temp-path "flow/context.edn")
          ran (quietly (fn [] (flow/run "checks" (checks-config [{:id :ok :run ["true"]}]) :context context)))]
      (is (= {:ok true :ran ["start" "checks/01-run" "checks/02-report"] :skipped [] :not-run []} (:value ran)))
      (is (= :passed (get-in (context/read-file context) [:results :ok :status])))
      (is (= ["start" "checks/01-run" "checks/02-report"] (map :stage (get-in (context/read-file context) [:flow :stages]))))
      (is (str/includes? (:out ran) "-- run the checks"))
      (is (str/includes? (:out ran) ":check :ok"))
      (is (str/includes? (:out ran) "=== the checks flow is done"))))
  (testing "standard: a stage marked :flow/always runs after one failed"
    (let [ran (quietly (fn [] (flow/run "checks" (checks-config []) :context (temp-path "c.edn") :args ["nope"])))]
      (is (false? (:ok (:value ran))))
      (is (= ["start" "checks/01-run" "checks/02-report"] (:ran (:value ran))))))
  (testing "edge: until a stage"
    (let [ran (quietly (fn [] (flow/run "checks" (checks-config []) :context (temp-path "c.edn") :until "checks/01-run")))]
      (is (= {:ran ["start" "checks/01-run"] :not-run ["checks/02-report"]} (select-keys (:value ran) [:ran :not-run])))))
  (testing "edge: a bad config stops it at start, and every stage is said not to have run"
    (let [ran (quietly (fn [] (flow/run "checks" (temp-path "missing.edn") :context (temp-path "c.edn"))))]
      (is (false? (:ok (:value ran))))
      (is (= ["start"] (:ran (:value ran))))
      (is (= ["checks/01-run" "checks/02-report"] (:not-run (:value ran))))))
  (testing "edge: until a stage, the summary says it stopped, not that it is done"
    (let [ran (quietly (fn [] (flow/run "checks" (checks-config [{:id :ok :run ["true"]}]) :context (temp-path "c.edn")
                                        :until "checks/01-run")))]
      (is (str/includes? (:out ran) "=== the checks flow stopped here"))
      (is (str/includes? (:out ran) "   not run (yet): checks/02-report"))
      (is (str/includes? (:out ran) "   so: go on with bb flow-run checks --from checks/02-report"))))
  (testing "standard: start says where the context came from, without dumping it"
    (let [ran (quietly (fn [] (flow/run "checks" (checks-config [{:id :ok :run ["true"]}]) :context (temp-path "c.edn")
                                        :until "checks/01-run")))]
      (is (str/includes? (:out ran) "trying: the checks flow's defaults (flow-bucket's config/checks.edn)"))
      (is (str/includes? (:out ran) "checks.edn sets checks; every other key keeps its default"))
      (is (not (str/includes? (first (str/split (:out ran) #"=== checks/01-run")) ":runs-on"))
          "start's own output")))
  (testing "edge: a failed stage: the summary says how to go on"
    (let [ran (quietly (fn [] (flow/run "checks" (checks-config []) :context (temp-path "c.edn"))))]
      (is (str/includes? (:out ran) "=== the checks flow FAILED\n   ran: start, checks/01-run, checks/02-report"))
      (is (str/includes? (:out ran) "   so: checks/01-run failed (why: above); once that is fixed, go on with bb flow-run checks --from checks/01-run"))))
  (testing "standard: --from goes on from the context a run left, without start"
    (let [context (temp-path "flow/context.edn")
          config (checks-config [{:id :ok :run ["true"]}])]
      (quietly (fn [] (flow/run "checks" config :context context :until "checks/01-run")))
      (let [ran (quietly (fn [] (flow/run "checks" nil :context context :from "checks/02-report")))]
        (is (= {:ok true :ran ["checks/02-report"] :skipped [] :not-run []} (:value ran)))
        (is (= ["start" "checks/01-run" "checks/02-report"]
               (map :stage (get-in (context/read-file context) [:flow :stages])))))))
  (testing "edge: --from a stage that isn't there, after --until, or with --overrides"
    (is (str/includes? (:out (quietly (fn [] (flow/run "checks" nil :from "checks/09-x")))) "no stage checks/09-x"))
    (is (str/includes? (:out (quietly (fn [] (flow/run "checks" nil :from "checks/02-report" :until "checks/01-run"))))
                       "checks/01-run comes before checks/02-report"))
    (is (str/includes? (:out (quietly (fn [] (flow/run "checks" nil :from "checks/02-report" :overrides "{}"))))
                       "--overrides goes to start")))
  (testing "edge: no such flow, no such stage"
    (is (str/includes? (:out (quietly (fn [] (flow/run "nope" "x.edn")))) "no flow"))
    (is (str/includes? (:out (quietly (fn [] (flow/run "checks" "x.edn" :until "checks/09-x")))) "no stage checks/09-x"))))
