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
  (is (not (flow/marked? "checks/01-run" :flow/always)))
  (is (not (flow/marked? "nope/01-x" :flow/always)) "edge: a stage that isn't there"))

(deftest plan
  (testing "standard: up to the first stage that publishes"
    (is (= {:run ["mirror/01-prepare" "mirror/02-copy" "mirror/03-commit"] :held ["mirror/04-push"]}
           (flow/plan "mirror" nil)))
    (is (= ["release/06-push"] (:held (flow/plan "release" nil))))
    (is (= {:run ["checks/01-run" "checks/02-report"] :held []} (flow/plan "checks" nil))))
  (testing "standard: until a stage"
    (is (= {:run ["release/01-prepare" "release/02-bump"]
            :held ["release/03-run-checks" "release/04-report-checks" "release/05-commit" "release/06-push"]}
           (flow/plan "release" "release/02-bump")))))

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
  (doseq [flow-name ["checks" "mirror" "release"]]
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
  (testing "edge: a bad config stops it at start"
    (let [ran (quietly (fn [] (flow/run "checks" (temp-path "missing.edn") :context (temp-path "c.edn"))))]
      (is (false? (:ok (:value ran))))
      (is (= ["start"] (:ran (:value ran))))))
  (testing "edge: no such flow, no such stage"
    (is (str/includes? (:out (quietly (fn [] (flow/run "nope" "x.edn")))) "no flow"))
    (is (str/includes? (:out (quietly (fn [] (flow/run "checks" "x.edn" :until "checks/09-x")))) "no stage checks/09-x"))))
