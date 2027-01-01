(ns flow-bucket.log-test
  (:require [bucket :as b]
            [bucket.log :as bucket-log]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.helpers.temp :refer [quietly]]
            [flow-bucket.log :as log]))

(defn- droplets-call
  "A stand-in for a fun-bucket call: a bucket of droplets, with an entry of its own."
  [{:keys [name]}]
  (-> (b/grab [{:id 7 :name name}])
      (bucket-log/info "GET /v2/droplets -> 200")))

(defn- failing-call
  [_]
  (b/fail (b/grab nil) "GET /v2/droplets -> 401"))

(defn- checks-run-call
  "As checks/run: failed, still holding every result."
  [_]
  (-> (b/grab nil)
      (b/fail "check tests failed")
      (assoc :value {:tests {:status :failed}})))

(defn- checks-report-call
  "As checks/report: failed, holding false."
  [_]
  (-> (b/grab nil)
      (b/fail "check tests failed")
      (assoc :value false)))

(defn- droplets-found
  [droplets]
  (str (count droplets) " droplet: " (-> droplets first :id)))

(defn- lines
  "The printed log lines' messages, without bucket's time and level."
  [out]
  (->> (str/split-lines out)
       (keep (partial re-find #":(trying|found|so|GET)[^\n]*"))
       (mapv first)))

(deftest call
  (testing "standard: trying, the call's own entries, found and so, in that order; the call's value"
    (let [{:keys [out value]} (quietly (fn []
                                         (log/call droplets-call {:name "fra1-02"}
                                                   {:trying "look for a droplet named fra1-02"
                                                    :found droplets-found
                                                    :so "adopting it"})))]
      (is (= [{:id 7 :name "fra1-02"}] value))
      (is (= [":trying: look for a droplet named fra1-02"
              ":GET /v2/droplets -> 200"
              ":found: 1 droplet: 7"
              ":so: adopting it"]
             (lines out)))))
  (testing "standard: a vector makes several lines; a nil sentence (or a function giving nil) adds none"
    (is (= [":GET /v2/droplets -> 200" ":found: one" ":found: 1 droplet: 7"]
           (lines (:out (quietly (fn [] (log/call droplets-call {} {:found ["one" nil droplets-found (constantly nil)]}))))))))
  (testing "standard: no sentences: only the call's own entries"
    (is (= [":GET /v2/droplets -> 200"] (lines (:out (quietly (fn [] (log/call droplets-call {} {})))))))))

(deftest call-fails
  (testing "edge: a failed call throws with its error, after printing trying; found and so are left out"
    (let [out (java.io.StringWriter.)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"401"
                            (binding [*out* out]
                              (log/call failing-call {} {:trying "look" :found "never" :so "never"}))))
      (is (= [":trying: look"] (lines (str out))))))
  (testing "edge: :keep-going gives a failed call's value (checks/run), with its sentences"
    (let [{:keys [out value]} (quietly (fn [] (log/call checks-run-call {} {:found "1 failed" :keep-going true})))]
      (is (= {:tests {:status :failed}} value))
      (is (= [":found: 1 failed"] (lines out)))))
  (testing "edge: a failed call holding false (checks/report) says nothing found"
    (let [out (java.io.StringWriter.)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (binding [*out* out]
                     (log/call checks-report-call {} {:found "every check passed" :so "the checks pass"}))))
      (is (= [] (lines (str out)))))))

(deftest say
  (testing "standard: sentences about no call, in order; gives nil"
    (let [{:keys [out value]} (quietly (fn [] (log/say {:trying "look" :found ["none" nil] :so "creating it"})))]
      (is (nil? value))
      (is (= [":trying: look" ":found: none" ":so: creating it"] (lines out))))))

(deftest listed
  (is (= "none" (log/listed [])))
  (is (= "fra1" (log/listed ["fra1"])))
  (is (= "fra1 and ams3" (log/listed ["fra1" "ams3"])))
  (is (= "a, b and c" (log/listed [:a :b :c])) "edge: keywords lose their colon")
  (is (= "a, b and c" (log/listed ["a" "b" "c"])))
  (is (= "a or b" (log/listed ["a" "b"] "or"))))
