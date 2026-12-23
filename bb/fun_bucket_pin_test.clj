(ns fun-bucket-pin-test
  (:require [clojure.test :refer [deftest is testing]]
            [fun-bucket-pin :as pin]))

(def a (apply str (repeat 40 "a")))
(def b (apply str (repeat 40 "b")))

(defn- step
  [sha]
  (str "env:\n  FUN_BUCKET_CLI: '{:deps {io.github.stoating/fun-bucket-cli {:git/url \"https://x\" :git/sha \""
       sha "\" :deps/root \"cli\"}}}'\n"))

(deftest deps-sha
  (is (= a (pin/deps-sha (str "{:deps {io.github.stoating/fun-bucket {:git/url \"u\" :git/sha \"" a "\"}}}")))))

(deftest sync-and-check
  (testing "the pin found, and set"
    (is (= [a] (pin/workflow-shas (step a))))
    (is (= (step b) (pin/with-sha (step a) b))))
  (testing "other shas (actions' pins) are left alone"
    (let [text (str "uses: actions/checkout@" a "\n" (step a))]
      (is (= (str "uses: actions/checkout@" a "\n" (step b)) (pin/with-sha text b)))))
  (testing "in step, out of step, or no pin"
    (is (= [] (pin/problems a [["x.yml" (step a)]])))
    (is (= [(str "x.yml: runs fb from " b ", deps.edn pins " a)] (pin/problems a [["x.yml" (step b)]])))
    (is (= ["x.yml: runs fb from no pinned fun-bucket commit"] (pin/problems a [["x.yml" "nothing"]])))))

(deftest the-workflows-are-in-step
  (is (= [] (pin/problems (pin/deps-sha (slurp "deps.edn"))
                          (mapv (fn [file] [file (slurp file)]) pin/workflows)))))
