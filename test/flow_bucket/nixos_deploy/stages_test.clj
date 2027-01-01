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

(def ^:private generations
  "What nix-env --list-generations answers on the node: 38 to 41, 41 current."
  ["  38   2026-12-30 11:02:10   "
   "  39   2026-12-31 09:14:55   "
   "  40   2027-01-01 17:58:30   "
   "  41   2027-01-01 18:44:29   (current)"])

(defn- node-answers
  "A stand-in for ssh/run on the node: its hostname, the system it runs (or a generation's), its generations, its
   state, its failed units."
  [{:keys [running state failed listed] :or {running system state "running" failed [] listed generations}}
   {:keys [command]}]
  (let [last-word (last command)]
    (cond
      (some #{"hostname"} command) ["fra1-01"]
      (some #{"--list-generations"} command) listed
      (and (some #{"readlink"} command) (re-find #"system-(\d+)-link/nixos-version" last-word))
      [(str "/nix/store/generation-" (second (re-find #"system-(\d+)-link" last-word)) "/nixos-version")]
      (some #{"readlink"} command) [running]
      (some #{"is-system-running"} command) [state]
      (some #{"--failed"} command) failed
      :else [])))

(defn- context
  [& {:as config}]
  (-> (context/defaults "nixos-deploy")
      (merge {:identity "/keys/id_ed25519" :dir (temp-dir "nixos") :domain "stoating.com"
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
      (testing "edge: :rollback must be false, true or a generation's number"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":rollback must be"
                              (run-quietly plan/main (context :rollback "yes") "fra1-01"))))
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

(deftest check-stage-for-a-rollback
  (let [calls (atom {})
        ctx (assoc (context) :node "fra1-01" :host-key host-key)]
    (with-redefs [nix/flake-check (recording calls :flake-check (constantly ["ok"]))
                  nix/build (recording calls :build (constantly [system]))
                  ssh/run (recording calls :run (partial node-answers {}))]
      (testing "standard: true: the generation before the current one, its system; nothing checked or built"
        (let [found (run-quietly check/main (assoc ctx :rollback true))]
          (is (= ["sudo" "nix-env" "-p" "/nix/var/nix/profiles/system" "--list-generations"]
                 (-> @calls :run first :command))
              "as root: nix-env takes the profile's lock")
          (is (= 40 (:generation found)))
          (is (= "/nix/store/generation-40" (:system found))
              "the system itself, past deploy-rs's activatable wrapper: what /run/current-system shows")
          (is (= ["readlink" "-f" "/nix/var/nix/profiles/system-40-link/nixos-version"]
                 (-> @calls :run second :command)))
          (is (empty? (:flake-check @calls)))
          (is (empty? (:build @calls)))))
      (testing "standard: a number: that generation"
        (is (= 38 (:generation (run-quietly check/main (assoc ctx :rollback 38))))))
      (testing "edge: a generation the node no longer keeps, or the current one"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no generation 12"
                              (run-quietly check/main (assoc ctx :rollback 12))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is the current one"
                              (run-quietly check/main (assoc ctx :rollback 41))))))
    (testing "edge: nothing before the current generation"
      (with-redefs [ssh/run (recording (atom {}) :run (partial node-answers {:listed ["  7   2027-01-01 18:44:29   (current)"]}))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"none before the current one"
                              (run-quietly check/main (assoc ctx :rollback true))))))))

(deftest dry-run-and-deploy-stages-for-a-rollback
  (let [calls (atom {})
        ctx (assoc (context) :node "fra1-01" :host-key host-key :rollback true :generation 40
                   :system "/nix/store/generation-40")]
    (with-redefs [nix/deploy (recording calls :deploy (constantly ["done"]))
                  ssh/run (recording calls :run (constantly []))]
      (testing "standard: the dry run is the generation's own, as root through sudo, pinned; no deploy-rs"
        (run-quietly dry-run/main ctx)
        (is (= ["sudo" "/nix/var/nix/profiles/system-40-link/bin/switch-to-configuration" "dry-activate"]
               (-> @calls :run last :command)))
        (is (= host-key (-> @calls :run last :host-key))))
      (testing "standard: the rollback points the profile at the generation, then activates it; no deploy-rs"
        (reset! calls {})
        (is (:deployed (run-quietly deploy/main ctx)))
        (is (= [["sudo" "nix-env" "-p" "/nix/var/nix/profiles/system" "--switch-generation" "40"]
                ["sudo" "/nix/var/nix/profiles/system/bin/switch-to-configuration" "switch"]]
               (mapv :command (:run @calls))))
        (is (empty? (:deploy @calls)))))))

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
