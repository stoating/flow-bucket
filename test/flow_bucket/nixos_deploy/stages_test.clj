(ns flow-bucket.nixos-deploy.stages-test
  "The nixos-deploy flow, stage by stage. What would reach the node (ssh, deploy-rs) or take minutes (nix) is
   replaced, and the calls kept to look at."
  (:require [bucket :as b]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.-core.context :as context]
            [flow-bucket.-core.flow :as flow]
            [flow-bucket.helpers.temp :refer [quietly temp-dir]]
            [flow-bucket.nixos-deploy.01-plan :as plan]
            [flow-bucket.nixos-deploy.02-check :as check]
            [flow-bucket.nixos-deploy.03-dry-run :as dry-run]
            [flow-bucket.nixos-deploy.04-deploy :as deploy]
            [flow-bucket.nixos-deploy.05-verify :as verify]
            [fun-bucket.http.core :as http]
            [fun-bucket.nix.core :as nix]
            [fun-bucket.ssh.core :as ssh]))

(def ^:private host-key
  "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIPVbAM8bLgrBm5w8brOfhyD0YzsKwfaFg3grmBODXSFK")

(def ^:private system
  "/nix/store/abc-nixos-system-fra1-01")

(defn- run-quietly
  [f & args]
  (:value (quietly (fn [] (apply f args)))))

(defn- recording
  "A stand-in for a fun-bucket function: keeps each call's options in `calls` under `k`, gives (answer options)."
  [calls k answer]
  (fn [& args]
    (let [options (if (map? (first args)) (first args) (apply hash-map args))]
      (swap! calls update k (fnil conj []) options)
      (b/grab (answer options)))))

(defn- node-answers
  "A stand-in for ssh/run on the node: its hostname, the system it runs, its state, its failed units."
  [{:keys [running state failed] :or {running system state "running" failed []}} {:keys [command]}]
  (cond
    (some #{"hostname"} command) ["fra1-01"]
    (some #{"readlink"} command) [running]
    (some #{"is-system-running"} command) [state]
    :else failed))

(defn- context
  [& {:as config}]
  (-> (context/defaults "nixos-deploy")
      (merge {:identity "/keys/id_ed25519" :dir (temp-dir "nixos")
              :host-keys {"fra1-01" host-key}
              :sites {"fra1-01" ["https://staging.zacharyrslade.com/"]}}
             config)
      (assoc :flow {:name "nixos-deploy" :stages []})))

(deftest plan-stage
  (let [calls (atom {})]
    (with-redefs [ssh/run (recording calls :run (partial node-answers {}))]
      (testing "standard: the node from the stage's argument, the host key pinned, one login as deploy"
        (let [planned (run-quietly plan/main (context) "fra1-01")]
          (is (= "fra1-01" (:node planned)))
          (is (= host-key (:host-key planned)))
          (is (= {:host "deploy@fra1-01.stoating.com" :host-key host-key :identity "/keys/id_ed25519"
                  :command ["hostname"]}
                 (-> @calls :run first (select-keys [:host :host-key :identity :command]))))))
      (testing "standard: or the node from the config"
        (is (= "fra1-01" (:node (run-quietly plan/main (context :node "fra1-01"))))))
      (testing "edge: a node with no pinned host key stops, before any login"
        (reset! calls {})
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no host key for fra1-02"
                              (run-quietly plan/main (context) "fra1-02")))
        (is (empty? (:run @calls))))
      (testing "edge: no node, or both or neither of :identity and :key-source"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"the node to deploy"
                              (run-quietly plan/main (context))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"give one of :identity"
                              (run-quietly plan/main (context :key-source "env:DEPLOY_SSH_KEY") "fra1-01")))))))

(deftest check-stage
  (let [calls (atom {})]
    (with-redefs [nix/flake-check (recording calls :flake-check (constantly ["ok"]))
                  nix/build (recording calls :build (constantly [system]))]
      (let [checked (run-quietly check/main (assoc (context) :node "fra1-01"))]
        (testing "standard: evaluated without building everything, the node's system built and kept"
          (is (true? (-> @calls :flake-check first :no-build)))
          (is (= [".#nixosConfigurations.fra1-01.config.system.build.toplevel"]
                 (-> @calls :build first :installables)))
          (is (= system (:system checked))))))))

(deftest dry-run-and-deploy-stages
  (let [calls (atom {})
        ctx (assoc (context) :node "fra1-01" :host-key host-key :system system)]
    (with-redefs [nix/deploy (recording calls :deploy (constantly ["done"]))]
      (testing "standard: the dry run activates nothing, pinned, skipping deploy-rs's own checks (stage 2 did them)"
        (run-quietly dry-run/main ctx)
        (is (= {:node "fra1-01" :host-key host-key :dry-activate true :skip-checks true :plain true}
               (-> @calls :deploy first (select-keys [:node :host-key :dry-activate :skip-checks :plain])))))
      (testing "standard: the deploy, with magic rollback, not a dry run"
        (is (:deployed (run-quietly deploy/main ctx)))
        (is (= {:node "fra1-01" :host-key host-key :magic-rollback true}
               (-> @calls :deploy last (select-keys [:node :host-key :magic-rollback]))))
        (is (nil? (-> @calls :deploy last :dry-activate))))
      (testing "standard: without magic rollback, when the config says so"
        (run-quietly deploy/main (assoc ctx :magic-rollback false))
        (is (false? (-> @calls :deploy last :magic-rollback)))))))

(deftest verify-stage
  (let [ctx (assoc (context) :node "fra1-01" :host-key host-key :system system)]
    (testing "standard: the new system, running, no failed units, the sites healthy"
      (let [calls (atom {})]
        (with-redefs [ssh/run (recording calls :run (partial node-answers {}))
                      http/wait (recording calls :http (constantly {:status 200}))]
          (is (:verified (run-quietly verify/main ctx)))
          (is (every? #{host-key} (map :host-key (:run @calls))))
          (is (= ["https://staging.zacharyrslade.com/"] (map :url (:http @calls)))))))
    (testing "edge: the old system still runs (magic rollback put it back)"
      (with-redefs [ssh/run (recording (atom {}) :run (partial node-answers {:running "/nix/store/old-system"}))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not /nix/store/abc-nixos-system-fra1-01"
                              (run-quietly verify/main ctx)))))
    (testing "edge: a failed unit, or a degraded system"
      (with-redefs [ssh/run (recording (atom {}) :run (partial node-answers {:state "degraded"
                                                                            :failed ["nginx.service loaded failed"]}))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed units:\nnginx.service"
                              (run-quietly verify/main ctx)))))
    (testing "edge: a node with no sites checks none"
      (with-redefs [ssh/run (recording (atom {}) :run (partial node-answers {}))]
        (is (:verified (run-quietly verify/main (assoc ctx :sites {}))))))))

(deftest a-run-here-pauses-before-the-deploy
  (is (= {:run ["nixos-deploy/01-plan" "nixos-deploy/02-check" "nixos-deploy/03-dry-run"]
          :held ["nixos-deploy/04-deploy" "nixos-deploy/05-verify"]}
         (flow/plan "nixos-deploy" nil nil))))
