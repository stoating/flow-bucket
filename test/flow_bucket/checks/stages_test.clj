(ns flow-bucket.checks.stages-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.checks.01-run :as run]
            [flow-bucket.checks.02-report :as report]
            [flow-bucket.helpers.temp :refer [quietly]]
            [fun-bucket.-base.input.core :as input]))

(def ctx
  {:checks [{:id :version :name "git version" :run ["git" "--version"]} {:id :broken :run ["git" "no-such-command"]}]
   :summary {:title "Checks"}})

(defn- run-quietly [f & args]
  (:value (quietly (fn [] (apply f args)))))

(deftest run-then-report
  (with-redefs [input/environment (constantly nil)]
    (testing "standard: only the ids given (over :only); the report passes"
      (let [ran (run-quietly run/main (assoc ctx :only [:broken]) "version")
            reported (run-quietly report/main ran)]
        (is (= [:version] (keys (:results ran))))
        (is (str/includes? (:table reported) "| git version | passed |"))))
    (testing "edge: every check runs even after one failed; the report fails"
      (let [ran (run-quietly run/main ctx)]
        (is (= {:version :passed :broken :failed} (update-vals (:results ran) :status)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"check :broken failed" (run-quietly report/main ran)))))
    (testing "edge: an id there isn't"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no check :nope" (run-quietly run/main ctx "nope"))))))

(deftest markers
  (is (:flow/always (meta #'report/main))))
