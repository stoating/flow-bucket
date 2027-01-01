(ns flow-bucket.dns.stages-test
  "The dns flow, stage by stage, against a DigitalOcean that is an atom of records."
  (:require [bucket :as b]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.-core.context :as context]
            [flow-bucket.-core.flow :as flow]
            [flow-bucket.dns.01-plan :as plan]
            [flow-bucket.dns.02-apply :as apply-stage]
            [flow-bucket.dns.03-verify :as verify]
            [flow-bucket.helpers.temp :refer [quietly]]
            [fun-bucket.digitalocean.core :as ocean]))

(defn- run-quietly
  [f & args]
  (:value (quietly (fn [] (apply f args)))))

(def ^:private records-at-start
  [{:id 1 :type "A" :name "@" :data "198.51.100.1" :ttl 300}
   {:id 2 :type "A" :name "www" :data "198.51.100.1" :ttl 300}
   {:id 3 :type "TXT" :name "@" :data "v=spf1 include:old.example ~all" :ttl 300}
   {:id 4 :type "MX" :name "@" :data "mail.example.com" :ttl 300}])

(defn- fake-dns
  "Stand-ins for fun-bucket's record functions over `state` (an atom of records); `calls` keeps what they did."
  [state calls]
  {#'ocean/records (fn [_] (b/grab @state))
   #'ocean/record-set (fn [{:keys [type data ttl] record-name :name}]
                        (swap! calls conj [:set type record-name data ttl])
                        (swap! state (fn [records]
                                       (let [kept (remove #(and (= type (:type %)) (= record-name (:name %))) records)]
                                         (conj (vec kept) {:id 99 :type type :name record-name :data data :ttl ttl}))))
                        (b/grab {}))
   #'ocean/record-delete (fn [{:keys [id]}]
                           (swap! calls conj [:delete id])
                           (swap! state (fn [records] (vec (remove #(= id (:id %)) records))))
                           (b/grab id))})

(defn- context
  [& {:as config}]
  (-> (context/defaults "dns")
      (merge {:domain "example.com"
              :records [{:type "A" :name "@" :data "203.0.113.7"}
                        {:type "A" :name "www" :data "198.51.100.1"}
                        {:type "A" :name "staging" :data "203.0.113.7" :ttl 60}
                        {:type "TXT" :name "@" :data "v=spf1 include:old.example ~all" :absent true}]}
             config)
      (assoc :flow {:name "dns" :stages []})))

(deftest what-a-record-needs
  (let [change #(:action (plan/change records-at-start 300 %))]
    (is (= :none (change {:type "A" :name "www" :data "198.51.100.1"})))
    (is (= :update (change {:type "A" :name "www" :data "198.51.100.1" :ttl 60})) "the TTL counts")
    (is (= :update (change {:type "A" :name "@" :data "203.0.113.7"})))
    (is (= :create (change {:type "AAAA" :name "@" :data "2001:db8::1"})))
    (is (= :delete (change {:type "TXT" :name "@" :absent true})) "without :data: any of that type and name")
    (is (= :none (change {:type "TXT" :name "@" :data "v=spf1 other" :absent true})) "with :data: only that value")
    (is (= :conflict (:action (plan/change (conj records-at-start {:id 5 :type "A" :name "www" :data "x" :ttl 300})
                                           300 {:type "A" :name "www" :data "198.51.100.1"}))))))

(deftest the-flow-against-a-fake-digitalocean
  (let [state (atom records-at-start)
        calls (atom [])]
    (with-redefs-fn (fake-dns state calls)
      (fn []
        (testing "standard: the plan names each change; nothing changes yet"
          (let [planned (run-quietly plan/main (context))]
            (is (= [:update :none :create :delete] (map :action (:changes planned))))
            (is (empty? @calls))
            (testing "standard: applying sets and deletes only what the config names; the MX record stays"
              (let [applied (run-quietly apply-stage/main planned)]
                (is (= 3 (:applied applied)))
                (is (= [[:set "A" "@" "203.0.113.7" 300] [:set "A" "staging" "203.0.113.7" 60] [:delete 3]] @calls))
                (is (some #(= "MX" (:type %)) @state))
                (testing "standard: the records are then as the config says"
                  (is (:verified (run-quietly verify/main applied))))))))
        (testing "standard: a second run has nothing to do"
          (is (every? #{:none} (map :action (:changes (run-quietly plan/main (context)))))))
        (testing "edge: two records where the config names one stops the plan"
          (swap! state conj {:id 7 :type "A" :name "www" :data "198.51.100.2" :ttl 300})
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"more than one record"
                                (run-quietly plan/main (context)))))))))

(deftest the-config-is-checked
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #":domain must be"
                        (run-quietly plan/main (context :domain nil))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"record 1 \(a www\): :type must be"
                        (run-quietly plan/main (context :records [{:type "a" :name "www" :data "x"}]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #":data must be its value"
                        (run-quietly plan/main (context :records [{:type "A" :name "www"}])))))

(deftest a-run-here-pauses-before-applying
  (is (= {:run ["dns/01-plan"] :held ["dns/02-apply" "dns/03-verify"]}
         (flow/plan "dns" nil nil))))
