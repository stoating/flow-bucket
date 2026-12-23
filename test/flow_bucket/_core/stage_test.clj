(ns flow-bucket.-core.stage-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.-core.context :as context]
            [flow-bucket.-core.stage :as stage]
            [flow-bucket.helpers.temp :refer [quietly temp-path]]
            [fun-bucket.-base.input.core]))

(defn add-note
  [ctx note]
  (assoc ctx :note note))

(defn stop
  [ctx]
  (assoc ctx :never (throw (ex-info "it stopped" {}))))

(defn bug
  [_]
  (/ 1 0))

(defn- ran
  [& args]
  (:value (quietly (fn [] (apply stage/run args)))))

(deftest stage-symbol
  (is (= 'flow-bucket.checks.01-run/main (stage/stage-symbol "checks/01-run")) "a flow's stage: its file's main")
  (is (= 'flow-bucket.release.01-prepare/main (stage/stage-symbol "release/01-prepare")))
  (is (= 'my.flow/step (stage/stage-symbol "my.flow/step")))
  (is (nil? (stage/stage-symbol "run")))
  (is (nil? (stage/stage-symbol "checks/"))))

(deftest stage-fn
  (is (= stage/start (stage/stage-fn "start")))
  (is (= add-note (stage/stage-fn "flow-bucket.-core.stage-test/add-note")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no stage nope/run" (stage/stage-fn "nope/run")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no stage run" (stage/stage-fn "run"))))

(deftest start
  (let [config (temp-path "config.edn")]
    (spit config "{:checks [{:id :a :run [\"git\"]}] :summary {:title \"Ours\"}}")
    (let [ctx (:value (quietly (fn [] (stage/start {:old 1} "checks" config))))]
      (is (= {:name "checks" :config config :stages []} (dissoc (:flow ctx) :run)))
      (is (= 40 (count (get-in ctx [:flow :run :sha]))) "where it runs: the commit, and on GitHub the run")
      (is (nil? (:old ctx)) "what was there before is not kept")
      (is (= [{:id :a :run ["git"]}] (:checks ctx)) "the config's values win")
      (is (= "Ours" (get-in ctx [:summary :title])))
      (is (= "ubuntu-latest" (:runs-on ctx)) "the defaults of every flow")
      (is (= [] (:only ctx)) "the flow's own defaults")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no flow \"nope\"" (stage/start {} "nope" (temp-path "c.edn")))))

(deftest run
  (let [config (temp-path "config.edn")
        path (temp-path "context.edn")]
    (spit config "{:repo \"o/r\"}")
    (testing "start: the config becomes the context, written to path"
      (let [started (quietly (fn [] (stage/run "start" ["checks" config] path)))]
        (is (:ok (:value started)))
        (is (= "o/r" (:repo (context/read-file path))))
        (is (str/includes? (:out started) "=== start: done"))
        (is (= {:stage "start" :ok true} (select-keys (peek (get-in (context/read-file path) [:flow :stages])) [:stage :ok])))))
    (testing "a stage adds to it, with args, and prints what it set; each stage is recorded"
      (let [noted (quietly (fn [] (stage/run "flow-bucket.-core.stage-test/add-note" ["hi"] path)))
            ctx (context/read-file path)]
        (is (= "hi" (:note ctx)))
        (is (str/includes? (:out noted) "{:set {:note \"hi\"}}"))
        (is (= [["start" ["checks" config]] ["flow-bucket.-core.stage-test/add-note" ["hi"]]]
               (map (juxt :stage :args) (get-in ctx [:flow :stages]))))))
    (testing "a stage that stops fails, says why, and hands on the context it was given"
      (let [stopped (quietly (fn [] (stage/run "flow-bucket.-core.stage-test/stop" [] path)))
            ctx (context/read-file path)]
        (is (= {:ok false :problem "it stopped"} (select-keys (:value stopped) [:ok :problem])))
        (is (str/includes? (:out stopped) "FAILED"))
        (is (= "hi" (:note ctx)))
        (is (= {:ok false :problem "it stopped"} (select-keys (peek (get-in ctx [:flow :stages])) [:ok :problem])))))
    (testing "a mistake in the code fails it, naming the exception"
      (let [failed (binding [*err* (java.io.StringWriter.)] (ran "flow-bucket.-core.stage-test/bug" [] path))]
        (is (re-find #"ArithmeticException" (:problem failed)))))
    (testing "no context, or no such stage: nothing is written"
      (is (re-find #"no file at" (:problem (ran "checks/01-run" [] (temp-path "none.edn")))))
      (let [before (slurp path)]
        (is (false? (:ok (ran "nope/run" [] path))))
        (is (= before (slurp path)))))))

(deftest arguments
  (is (= {:path stage/default-path :args ["checks/01-run" "jvm"]} (stage/arguments ["checks/01-run" "jvm"])))
  (is (= {:path "c.edn" :args ["checks/01-run"]} (stage/arguments ["checks/01-run" "--context" "c.edn"])))
  (is (= {:path stage/default-path :overrides "{:a 1}" :args ["start" "checks" "c.edn"]}
         (stage/arguments ["start" "checks" "--overrides" "{:a 1}" "c.edn"]))))

(deftest run-hands-the-context-to-github
  (let [config (temp-path "config.edn")
        output (temp-path "output")]
    (spit config "{:target \"o/r\"}")
    (with-redefs [fun-bucket.-base.input.core/environment (fn [variable] (when (= "GITHUB_OUTPUT" variable) output))]
      (ran "start" ["mirror" config] (temp-path "context.edn")))
    ;; each output between delimiters (name<<delimiter, the value, the delimiter): GitHub's form for any text
    (let [outputs (into {} (map (fn [[_ output-name _delimiter value]] [output-name value])
                                (re-seq #"(?s)([\w-]+)<<(\S+)\n(.*?)\n\2\n" (slurp output))))]
      (is (str/includes? (get outputs "context") "\"target\":\"o/r\""))
      (is (= "o/r" (:target (edn/read-string (get outputs "context-edn"))))))))

(deftest overrides
  (let [config (temp-path "config.edn")
        path (temp-path "context.edn")]
    (spit config "{:runs-on \"from-config\" :tools {:bb \"1\"}}")
    (testing "over the defaults and the config"
      (ran "start" ["checks" config] path "{:runs-on \"big\" :tools {:java \"21\"}}")
      (let [ctx (context/read-file path)]
        (is (= "big" (:runs-on ctx)))
        (is (= {:java "21" :bb "1"} (select-keys (:tools ctx) [:java :bb])))))
    (testing "blank: none"
      (ran "start" ["checks" config] path "  ")
      (is (= "from-config" (:runs-on (context/read-file path)))))
    (testing "not an EDN map: the stage fails, nothing is written"
      (let [before (slurp path)]
        (is (re-find #"not an EDN map" (:problem (ran "start" ["checks" config] path "[1"))))
        (is (= before (slurp path)))))))
