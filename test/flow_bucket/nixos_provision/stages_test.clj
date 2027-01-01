(ns flow-bucket.nixos-provision.stages-test
  "The nixos-provision flow, stage by stage, against an in-memory DigitalOcean and a git repository standing in for
   the flake. The host key and its recipient are made by the real ssh-keygen and ssh-to-age; what would reach a
   machine (ssh, nixos-anywhere) or take minutes (nix) is replaced, and the calls kept to look at."
  (:require [bucket :as b]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.helpers.repos :refer [git!]]
            [flow-bucket.helpers.temp :refer [quietly temp-dir]]
            [flow-bucket.nixos-provision.01-plan :as plan]
            [flow-bucket.nixos-provision.02-droplet :as droplet]
            [flow-bucket.nixos-provision.03-host-key :as host-key]
            [flow-bucket.nixos-provision.04-host-config :as host-config]
            [flow-bucket.nixos-provision.05-check :as check]
            [flow-bucket.nixos-provision.06-dns :as dns]
            [flow-bucket.nixos-provision.07-install :as install]
            [flow-bucket.nixos-provision.08-verify :as verify]
            [flow-bucket.nixos-provision.09-shrink :as shrink]
            [flow-bucket.nixos-provision.10-finish :as finish]
            [flow-bucket.nixos-provision.helpers :as h]
            [fun-bucket.github.core :as github]
            [fun-bucket.http.core :as http]
            [fun-bucket.nix.core :as nix]
            [fun-bucket.ssh.core :as ssh]))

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

(defn- systemd-answers
  "A stand-in for ssh/run's output on the droplet: `state` for is-system-running, `failed` for --failed."
  [state failed {:keys [command]}]
  (if (some #{"is-system-running"} command)
    [state]
    failed))

(defn- posted
  "The requests that changed something in the fake cloud: [method path]."
  [cloud]
  (->> (:requests @cloud)
       (remove (comp #{:get} :method))
       (mapv (juxt :method :path))))

(deftest plan-stage
  (let [cloud (atom (h/account))]
    (h/with-digitalocean
      cloud
      (fn []
        (testing "standard: the config checked, fra1 chosen, the prices and the SSH key found, nothing changed"
          (let [planned (run-quietly plan/main (h/context (h/flake!)))]
            (is (= "fra1" (:region planned)))
            (is (= {:install 12.0 :final 6.0} (:price planned)))
            (is (= 500 (:ssh-key-id planned)))
            (is (= "secrets/fra1-02.yaml" (:secrets-file planned)))
            (is (= [] (posted cloud)))))
        (testing "standard: fra1 doesn't offer the install size: ams3, the fallback"
          (let [{:keys [out value]} (quietly (fn [] (plan/main (h/context (h/flake!) :install-size "s-2vcpu-4gb"))))]
            (is (= "ams3" (:region value)))
            (is (= {:install 24.0 :final 6.0} (:price value)))
            (is (str/includes? out "trying: the regions in order, fra1 and ams3, for s-1vcpu-1gb and s-2vcpu-4gb"))
            (is (str/includes? out "found: fra1 doesn't offer s-2vcpu-4gb now"))
            (is (str/includes? out "so: the droplet goes in ams3, not fra1 (the first choice)"))
            (is (str/includes? out "fra1-02 is named for fra1 but will be in ams3"))))
        (testing "standard: nor the size"
          (is (= "ams3" (:region (run-quietly plan/main (h/context (h/flake!) :size "s-2vcpu-4gb" :install-size nil))))))
        (testing "standard: no :install-size: one price"
          (is (= {:install 6.0 :final 6.0} (:price (run-quietly plan/main (h/context (h/flake!) :install-size nil))))))
        (testing "edge: no region offers the sizes"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no region of \[.fra1.\] offers s-1vcpu-1gb and s-2vcpu-4gb"
                                (run-quietly plan/main (h/context (h/flake!) :install-size "s-2vcpu-4gb"
                                                         :fallback-regions []))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no region of \[.fra1. .ams3.\] offers s-8vcpu"
                                (run-quietly plan/main (h/context (h/flake!) :size "s-8vcpu")))))
        (testing "edge: :fallback-regions not a vector of regions"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":fallback-regions must be"
                                (run-quietly plan/main (h/context (h/flake!) :fallback-regions "ams3")))))
        (testing "edge: no such SSH key, or an identity that isn't it"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no DigitalOcean SSH key named nope"
                                (run-quietly plan/main (h/context (h/flake!) :ssh-key "nope"))))
          (let [other (h/identity-file!)]
            (spit (str other ".pub") "ssh-ed25519 AAAAother me@here\n")
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is not the DigitalOcean key"
                                  (run-quietly plan/main (h/context (h/flake!) :identity other))))))
        (testing "edge: a host already in the hosts file, or not there when only checked"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"fra1-01 is in the hosts file already"
                                (run-quietly plan/main (h/context (h/flake!) :host "fra1-01"))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"run the prepare part first"
                                (run-quietly plan/main (h/context (h/flake!) :host-config :check)))))
        (testing "edge: a bad config names every problem"
          (let [problem (try (run-quietly plan/main (h/context (h/flake!) :host "Fra1_02" :identity nil))
                             (catch clojure.lang.ExceptionInfo e (ex-message e)))]
            (is (str/includes? problem ":host"))
            (is (str/includes? problem ":identity"))))))))

(deftest droplet-stage
  (let [cloud (atom (h/account))]
    (h/with-digitalocean
      cloud
      (fn []
        (let [planned (run-quietly plan/main (h/context (h/flake!)))
              made (run-quietly droplet/main planned)]
          (testing "standard: created with the key and tags, waited for, its address read"
            (is (= {:id 1000 :adopted false :size "s-1vcpu-1gb"
                    :address "203.0.113.7" :gateway "203.0.112.1" :prefix-length 20}
                   (:droplet made)))
            (is (= {:name "fra1-02" :region "fra1" :size "s-1vcpu-1gb" :image "ubuntu-24-04-x64"
                    :ssh_keys [500] :tags ["nixos"]}
                   (-> (filter (comp #{:post} :method) (:requests @cloud)) first :body))))
          (testing "standard: a run again adopts it; plan refuses it unless :adopt"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"a droplet named fra1-02 is there already"
                                  (run-quietly plan/main (h/context (h/flake!)))))
            (let [again (run-quietly droplet/main (run-quietly plan/main (h/context (h/flake!) :adopt true)))]
              (is (= {:id 1000 :adopted true} (select-keys (:droplet again) [:id :adopted])))
              (is (= 1 (count (:droplets @cloud)))))))))))

(defn- with-a-droplet
  [ctx]
  (assoc ctx
         :price {:install 12.0 :final 12.0}
         :droplet {:id 1000 :size "s-1vcpu-2gb" :address "203.0.113.7" :gateway "203.0.112.1" :prefix-length 20}))

(defn- host-key-stage-with-the-tools
  []
  (let [made (run-quietly host-key/main (h/context (h/flake!)))
        key-file (io/file (:files-dir made) "etc/ssh/ssh_host_ed25519_key")]
    (testing "standard: the key in a private folder, its pin and recipient in the context, never the key"
      (is (.isFile key-file))
      (is (str/starts-with? (:host-key made) "ssh-ed25519 AAAA"))
      (is (str/starts-with? (:age-recipient made) "age1"))
      (is (not (str/includes? (pr-str made) "PRIVATE KEY"))))
    (testing "standard: a run again keeps it"
      (is (= (select-keys made [:files-dir :host-key :age-recipient])
             (select-keys (run-quietly host-key/main made) [:files-dir :host-key :age-recipient]))))
    (run-quietly finish/delete-the-private-folder made)))

(deftest host-key-stage
  (if-not (and (h/on-path? "ssh-keygen") (h/on-path? "ssh-to-age"))
    (println "host-key-stage: skipped, as ssh-keygen or ssh-to-age isn't on PATH (the devenv shell has both)")
    (host-key-stage-with-the-tools)))

(deftest host-config-stage-from-the-config
  (let [dir (h/flake!)
        ctx (-> (h/context dir) with-a-droplet
                (assoc :secrets-file nil
                       :host-fields {:domain "zone" :address "ip" :prefix-length "prefix" :gateway "via"}))
        hosts (io/file dir "modules/hosts/digital-ocean/hosts.json")]
    (testing "standard: the entry's JSON keys are the config's :host-fields, in their order"
      (run-quietly host-config/main ctx)
      (is (str/includes? (slurp hosts)
                         (str "  \"fra1-02\": {\n    \"zone\": \"stoating.com\",\n    \"ip\": \"203.0.113.7\",\n"
                              "    \"prefix\": 20,\n    \"via\": \"203.0.112.1\"\n  }"))))
    (testing "standard: no :secrets-file: the secrets aren't looked at, only the hosts file is staged"
      (is (= ["modules/hosts/digital-ocean/hosts.json"] (:staged (run-quietly host-config/main ctx)))))))

(deftest host-config-stage
  (let [dir (h/flake!)
        ctx (-> (h/context dir) with-a-droplet (assoc :secrets-file "secrets/fra1-02.yaml" :age-recipient "age1x"))
        hosts (io/file dir "modules/hosts/digital-ocean/hosts.json")]
    (testing "standard: the entry added in the file's own layout, and staged"
      (let [done (run-quietly host-config/main ctx)]
        (is (= (str/replace h/hosts-json #"\n\}\n$"
                            (str ",\n  \"fra1-02\": {\n    \"domain\": \"stoating.com\",\n"
                                 "    \"address\": \"203.0.113.7\",\n    \"prefixLength\": 20,\n"
                                 "    \"gateway\": \"203.0.112.1\"\n  }\n}\n"))
               (slurp hosts)))
        (is (= ["modules/hosts/digital-ocean/hosts.json"] (:staged done)))
        (is (= "M  modules/hosts/digital-ocean/hosts.json" (str/trim (git! dir "status" "--short"))))))
    (testing "standard: a run again changes nothing"
      (let [before (slurp hosts)]
        (run-quietly host-config/main ctx)
        (is (= before (slurp hosts)))))
    (testing "standard: :check passes on the entry, fails without it, and writes nothing"
      (is (some? (run-quietly host-config/main (assoc ctx :host-config :check))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"committed beforehand"
                            (run-quietly host-config/main (-> ctx
                                                              (assoc :host-config :check)
                                                              (assoc-in [:droplet :address] "203.0.113.8"))))))
    (testing "edge: a host with secrets needs its recipient in .sops.yaml first"
      (io/make-parents (io/file dir "secrets/x"))
      (spit (io/file dir "secrets/fra1-02.yaml") "sops: {}\n")
      (spit (io/file dir ".sops.yaml") "keys:\n  - &zack age1zack\n")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?s)must name the host's recipient.*&fra1-02 age1x"
                            (run-quietly host-config/main ctx))))))

(defn- github-answers
  "A stand-in for github/api: no open pull request yet, then the one opened."
  [open {:keys [method]}]
  (if (= "POST" method)
    {:number 12 :html_url "https://github.com/o/nixos/pull/12"}
    open))

(deftest host-config-opens-a-pull-request
  (let [{:keys [dir remote]} (h/flake-with-remote!)
        ctx (-> (h/context dir :host-config :pr) with-a-droplet
                (assoc :secrets-file "secrets/fra1-02.yaml" :age-recipient "age1x" :region "fra1"))
        calls (atom {})]
    (with-redefs [github/run-info (recording calls :run-info (constantly {:repository "o/nixos"
                                                                          :url "https://github.com/o/nixos/actions/runs/1"}))
                  github/api (recording calls :api (partial github-answers []))]
      (let [done (run-quietly host-config/main ctx)]
        (testing "standard: the entry committed and pushed to provision/<host>, as the bot; main untouched"
          (is (str/includes? (git! remote "show" "provision/fra1-02:modules/hosts/digital-ocean/hosts.json")
                             "\"fra1-02\""))
          (is (= "Provision fra1-02" (str/trim (git! remote "log" "-1" "--format=%s" "provision/fra1-02"))))
          (is (= "github-actions[bot]" (str/trim (git! remote "log" "-1" "--format=%cn" "provision/fra1-02"))))
          (is (not (str/includes? (git! remote "show" "main:modules/hosts/digital-ocean/hosts.json") "fra1-02"))))
        (testing "standard: it looked for an open pull request, then opened one into main"
          (is (= ["/repos/o/nixos/pulls?state=open&head=o:provision/fra1-02" "/repos/o/nixos/pulls"]
                 (mapv :path (:api @calls))))
          (is (= {:title "Provision fra1-02" :head "provision/fra1-02" :base "main"}
                 (-> @calls :api last :body (json/read-str :key-fn keyword) (select-keys [:title :head :base]))))
          (is (str/includes? (-> @calls :api last :body) "part: install"))
          (is (= {:number 12 :url "https://github.com/o/nixos/pull/12" :branch "provision/fra1-02"}
                 (:pull-request done))))))
    (testing "standard: a run again (a fresh checkout, as in a workflow) pushes again, finds the open pull request and opens no second one"
      (let [again (atom {})
            fresh (temp-dir "nixos-again")]
        (git! "." "clone" "-q" remote fresh)
        (with-redefs [github/run-info (recording again :run-info (constantly {:repository "o/nixos"
                                                                              :url "https://github.com/o/nixos/actions/runs/2"}))
                      github/api (recording again :api (partial github-answers [{:number 12
                                                                                 :html_url "https://github.com/o/nixos/pull/12"}]))]
          (run-quietly host-config/main (assoc ctx :dir fresh))
          (is (= 1 (count (:api @again))) "only the look")
          (is (= "Provision fra1-02" (str/trim (git! remote "log" "-1" "--format=%s" "provision/fra1-02")))))))
    (testing "edge: not in a workflow run, :pr stops"
      (with-redefs [github/run-info (recording calls :run-info (constantly {:repository "local"}))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"from a workflow run"
                              (run-quietly host-config/main (-> (h/context (:dir (h/flake-with-remote!)) :host-config :pr)
                                                                with-a-droplet
                                                                (assoc :secrets-file "secrets/fra1-02.yaml")))))))
    (testing "edge: a host with secrets isn't provisioned from a workflow"
      (let [{:keys [dir]} (h/flake-with-remote!)]
        (io/make-parents (io/file dir "secrets/x"))
        (spit (io/file dir "secrets/fra1-02.yaml") "sops: {}\n")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't provision it yet"
                              (run-quietly host-config/main (-> (h/context dir :host-config :pr) with-a-droplet
                                                                (assoc :secrets-file "secrets/fra1-02.yaml")))))))))

(deftest check-stage
  (let [dir (h/flake!)
        calls (atom {})]
    (with-redefs [nix/flake-check (recording calls :flake-check (constantly ["ok"]))
                  nix/build (recording calls :build (constantly ["/nix/store/abc-nixos-system-fra1-02"]))]
      (spit (io/file dir "modules/hosts/digital-ocean/hosts.json") "{}\n")
      (git! dir "add" ".")
      (let [{:keys [out value]} (quietly (fn [] (check/main (h/context dir))))]
        (testing "standard: checked without building everything, the host's system built, the change shown"
          (is (= [{:dir dir :no-build true}] (:flake-check @calls)))
          (is (= [".#nixosConfigurations.fra1-02.config.system.build.toplevel"]
                 (-> @calls :build first :installables)))
          (is (= "/nix/store/abc-nixos-system-fra1-02" (:system value)))
          (is (str/includes? out "-  \"fra1-01\": {")))))))

(deftest dns-stage
  (let [cloud (atom (h/account))]
    (h/with-digitalocean
      cloud
      (fn []
        (testing "standard: the A record, TTL 300"
          (let [done (run-quietly dns/main (with-a-droplet (h/context (h/flake!))))]
            (is (= {:name "fra1-02.stoating.com" :data "203.0.113.7"} (select-keys (:record done) [:name :data])))
            (is (= [{:type "A" :name "fra1-02" :data "203.0.113.7" :ttl 300}]
                   (mapv #(dissoc % :id) (get-in @cloud [:records "stoating.com"]))))))))))

(deftest install-stage
  (let [calls (atom {})
        ctx (-> (h/context (h/flake!)) with-a-droplet (assoc :files-dir "/tmp/files"))]
    (with-redefs [ssh/wait (recording calls :wait (constantly []))
                  nix/anywhere (recording calls :anywhere (constantly []))]
      (testing "standard: waits for root without pinning, then installs with the host key's folder"
        (let [done (run-quietly install/main ctx)]
          (is (:installed done))
          (is (= {:host "root@203.0.113.7" :accept-new-host-key true :identity (:identity ctx)}
                 (-> @calls :wait first (select-keys [:host :accept-new-host-key :identity]))))
          (is (= {:node "fra1-02" :target "root@203.0.113.7" :extra-files "/tmp/files" :stream true
                  :identity (:identity ctx)}
                 (-> @calls :anywhere first (select-keys [:node :target :extra-files :stream :identity]))))
          (is (nil? (-> @calls :anywhere first :phases)))))
      (testing "standard: an install gone on with, from some phases"
        (run-quietly install/main ctx "disko" "install" "reboot")
        (is (= ["disko" "install" "reboot"] (-> @calls :anywhere last :phases))))
      (testing "standard: grown to :install-size first, the disk kept, when it isn't that size"
        (let [cloud (atom (h/account))]
          (h/with-digitalocean
            cloud
            (fn []
              (let [made (run-quietly droplet/main (run-quietly plan/main (h/context (h/flake!))))
                    done (run-quietly install/main (assoc made :files-dir "/tmp/files"))]
                (is (= "s-1vcpu-2gb" (get-in done [:droplet :size])))
                (is (= [["shutdown" nil nil] ["resize" "s-1vcpu-2gb" false] ["power_on" nil nil]]
                       (->> (:requests @cloud) (keep :body) (filter :type) (mapv (juxt :type :size :disk)))))
                (is (= "active" (get-in @cloud [:droplets 1000 :status]))))))))
      (testing "edge: not a phase"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a phase"
                              (run-quietly install/main ctx "format"))))))
  (testing "edge: a droplet that refuses root (one running NixOS already) is left alone: not grown, not erased"
    (let [cloud (atom (h/account))
          calls (atom {})]
      (h/with-digitalocean
        cloud
        (fn []
          (let [made (run-quietly droplet/main (run-quietly plan/main (h/context (h/flake!))))
                before (count (:requests @cloud))]
            (with-redefs [ssh/wait (fn [& _] (b/fail (b/grab nil) "ssh root@203.0.113.7: Permission denied"))
                          nix/anywhere (recording calls :anywhere (constantly []))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?s)not erased.*can't be used.*already runs NixOS"
                                    (run-quietly install/main (assoc made :files-dir "/tmp/files"))))
              (is (= before (count (:requests @cloud))) "no droplet action")
              (is (empty? (:anywhere @calls)) "no install"))))))))

(deftest verify-stage
  (let [ctx (-> (h/context (h/flake!) :sites ["https://fra1-02.stoating.com/"])
                with-a-droplet
                (assoc :host-key "ssh-ed25519 AAAAhost"))]
    (testing "standard: pinned to the host key, running, no failed units, the sites healthy"
      (let [calls (atom {})]
        (with-redefs [ssh/wait (recording calls :wait (constantly ["running"]))
                      ssh/run (recording calls :run (partial systemd-answers "running" []))
                      http/wait (recording calls :http (constantly {:status 200}))]
          (is (:verified (run-quietly verify/main ctx)))
          (is (every? #{"ssh-ed25519 AAAAhost"} (map :host-key (concat (:wait @calls) (:run @calls)))))
          (is (every? #{"admin@203.0.113.7"} (map :host (:wait @calls))))
          (is (= ["https://fra1-02.stoating.com/"] (map :url (:http @calls)))))))
    (testing "edge: a failed unit stops it"
      (let [calls (atom {})]
        (with-redefs [ssh/wait (recording calls :wait (constantly ["running"]))
                      ssh/run (recording calls :run (partial systemd-answers "degraded"
                                                             ["nginx.service loaded failed failed"]))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed units:\nnginx.service"
                                (run-quietly verify/main ctx)))
          (is (= 1 (count (:wait @calls))) "a degraded system is reported at once, not waited on"))))
    (testing "edge: not running, with no failed unit listed"
      (let [calls (atom {})]
        (with-redefs [ssh/wait (recording calls :wait (constantly []))
                      ssh/run (recording calls :run (partial systemd-answers "maintenance" []))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"the system is maintenance, not running"
                                (run-quietly verify/main ctx))))))))

(deftest shrink-stage
  (let [cloud (atom (h/account))
        calls (atom {})]
    (h/with-digitalocean
      cloud
      (fn []
        (with-redefs [ssh/wait (recording calls :wait (constantly []))
                      ssh/run (recording calls :run (partial systemd-answers "running" []))
                      nix/anywhere (recording calls :anywhere (constantly []))]
          (let [made (run-quietly droplet/main (run-quietly plan/main (h/context (h/flake!))))
                installed (run-quietly install/main (assoc made :files-dir "/tmp/files"))
                before (count (:requests @cloud))
                shrunk (run-quietly shrink/main installed)]
            (testing "standard: shut down, resized back to :size without the disk, powered on, checked again"
              (is (= "s-1vcpu-1gb" (get-in shrunk [:droplet :size])))
              (is (= "s-1vcpu-1gb" (get-in @cloud [:droplets 1000 :size_slug])))
              (is (= [["shutdown" nil nil] ["resize" "s-1vcpu-1gb" false] ["power_on" nil nil]]
                     (->> (drop before (:requests @cloud)) (keep :body) (filter :type) (mapv (juxt :type :size :disk)))))
              (is (= "active" (get-in @cloud [:droplets 1000 :status])))
              (is (= 3 (count (:wait @calls)))
                  "root's check and its wait after the grow, before the install; the admin's after the shrink"))
            (testing "standard: nothing to do when it is :size already"
              (let [after (count (:requests @cloud))]
                (run-quietly shrink/main shrunk)
                (is (= after (count (:requests @cloud))))))))))))

(deftest finish-stage
  (let [dir (temp-dir "files")
        _ (spit (io/file dir "key") "secret")
        ctx (-> (h/context (h/flake!)) with-a-droplet (assoc :files-dir dir))
        {:keys [out value]} (quietly (fn [] (finish/main ctx)))]
    (testing "standard: the private folder deleted, and what was made said"
      (is (not (.exists (io/file dir))))
      (is (nil? (:files-dir value)))
      (is (str/includes? out "found: fra1-02.stoating.com is running NixOS: droplet 1000 at 203.0.113.7"))
      (is (str/includes? out "$12.0/mo"))
      (is (str/includes? out "fb nix deploy fra1-02")))))
