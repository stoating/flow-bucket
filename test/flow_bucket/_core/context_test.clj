(ns flow-bucket.-core.context-test
  (:require [clojure.test :refer [deftest is testing]]
            [flow-bucket.-core.context :as context]
            [flow-bucket.helpers.temp :refer [quietly temp-path]]))

(deftest read-file
  (let [path (temp-path "context.edn")]
    (testing "a map"
      (context/write-file {:a 1} path)
      (is (= {:a 1} (context/read-file path))))
    (testing "no file, not EDN, not a map: it throws, saying why"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no file at nowhere.edn"
                            (:value (quietly (fn [] (context/read-file "nowhere.edn"))))))
      (spit path "{:a")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not readable EDN" (context/read-file path)))
      (spit path "[1 2]")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"holds no map" (context/read-file path))))))

(deftest write-file
  (let [path (temp-path "deeper/context.edn")]
    (context/write-file {:checks [{:id :jvm}] :a/b 1} path)
    (is (= {:checks [{:id :jvm}] :a/b 1} (context/read-file path)) "folders are made")
    (is (re-find #"\{:checks" (slurp path)) "namespaced keys stay readable")))

(deftest deep-merge
  (is (= {:a {:b 1 :c 3} :d [3]} (context/deep-merge {:a {:b 1 :c 2} :d [1 2]} {:a {:c 3} :d [3]})))
  (is (= {:a nil} (context/deep-merge {:a {:b 1}} {:a nil})) "any value replaces, nil too")
  (is (= {:a 1} (context/deep-merge nil {:a 1}))))

(deftest read-overrides
  (is (= {} (context/read-overrides nil)))
  (is (= {} (context/read-overrides "  ")))
  (is (= {:a 1} (context/read-overrides "{:a 1}")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not an EDN map" (context/read-overrides "[1 2]")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not an EDN map" (context/read-overrides "{:a"))))

(deftest defaults
  (let [checks (context/defaults "checks")]
    (is (= "ubuntu-latest" (:runs-on checks)) "_core.edn")
    (is (= "Checks" (get-in checks [:summary :title])) "checks.edn"))
  (is (= "" (get-in (context/defaults "mirror") [:tools :clojure-cli])) "a flow's own over _core.edn")
  (is (= "25" (get-in (context/defaults "mirror") [:tools :java])) "merged key by key")
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no flow" (context/defaults "../x")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no flow" (context/defaults "nope"))))

(deftest changes
  (is (= {:b 3 :c 4} (context/changes {:a 1 :b 2} {:a 1 :b 3 :c 4})))
  (is (= {} (context/changes {:a 1} {:a 1}))))
