(ns flow-bucket.app-deploy.stages-test
  "The app-deploy flow, stage by stage. What would reach the host (ssh, rsync, HTTP) or take minutes (the build) is
   replaced, and the calls kept to look at."
  (:require [bucket :as b]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.-core.context :as context]
            [flow-bucket.-core.flow :as flow]
            [flow-bucket.app-deploy.01-plan :as plan]
            [flow-bucket.app-deploy.02-build :as build]
            [flow-bucket.app-deploy.03-ship :as ship]
            [flow-bucket.app-deploy.04-release :as release]
            [flow-bucket.app-deploy.05-verify :as verify]
            [flow-bucket.app-deploy.06-prune :as prune]
            [flow-bucket.helpers.temp :refer [quietly temp-dir]]
            [fun-bucket.checks.core :as checks]
            [fun-bucket.git.core :as git]
            [fun-bucket.http.core :as http]
            [fun-bucket.ssh.core :as ssh]))

(def ^:private host-key
  "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIPVbAM8bLgrBm5w8brOfhyD0YzsKwfaFg3grmBODXSFK")

(def ^:private sha
  "0123456789abcdef0123456789abcdef01234567")

(def ^:private releases
  "/var/lib/myapp/releases")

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

(defn- failing
  "A stand-in that fails, keeping its calls like `recording`."
  [calls k message]
  (fn [& args]
    (swap! calls update k (fnil conj []) (first args))
    (b/fail (b/grab nil) message)))

(defn- host-answers
  "A stand-in for ssh/run on the host: the two links (named `names`), the releases folder's entries."
  [{:keys [current previous entries names] :or {current "aaaaaaaaaaaa" previous "bbbbbbbbbbbb" entries []
                                               names ["current" "previous"]}}
   {:keys [command]}]
  (cond
    (some #{"echo"} command) [(str (first names) "=" current) (str (second names) "=" previous)]
    (some #{"ls"} command) entries
    :else []))

(defn- context
  [& {:as config}]
  (-> (context/defaults "app-deploy")
      (merge {:app "myapp" :kind :file
              :build [{:id :build :name "Build the jar" :run ["clojure" "-T:build" "uber"]}]
              :artifact "target/myapp.jar"
              :node "web-01" :domain "example.com" :host-key host-key :identity "/keys/id_ed25519_release"
              :service "{app}.service"
              :health "https://myapp.example.com/healthz"
              :dir (temp-dir "repo")}
             config)
      (assoc :flow {:name "app-deploy" :stages []})))

(defn- planned
  "The context after stage 1, as the later stages get it."
  [& {:as more}]
  (merge (context) {:releases releases :service "myapp.service" :release "0123456789ab"
                    :current "aaaaaaaaaaaa" :previous "bbbbbbbbbbbb"}
         more))

(deftest plan-stage
  (let [calls (atom {})]
    (with-redefs [git/head (recording calls :head (constantly sha))
                  git/status (recording calls :status (constantly []))
                  ssh/run (recording calls :run (partial host-answers {}))]
      (testing "standard: the templates filled in, the release named, the links read as the release user, pinned"
        (let [ctx (run-quietly plan/main (context))]
          (is (= releases (:releases ctx)))
          (is (= "myapp.service" (:service ctx)))
          (is (= "0123456789ab" (:release ctx)))
          (is (= ["aaaaaaaaaaaa" "bbbbbbbbbbbb"] ((juxt :current :previous) ctx)))
          (is (= {:host "release@web-01.example.com" :host-key host-key :identity "/keys/id_ed25519_release"
                  :connect-timeout 20}
                 (-> @calls :run first (select-keys [:host :host-key :identity :connect-timeout]))))))
      (testing "standard: everything from the config: the folder, no service, the links' names, the release's length"
        (reset! calls {})
        (with-redefs [ssh/run (recording calls :run (partial host-answers {:names ["live" "before"]}))]
          (let [ctx (run-quietly plan/main (context :releases "/srv/{app}" :service nil :current-link "live"
                                                    :previous-link "before" :release-length 8))]
            (is (= "/srv/myapp" (:releases ctx)))
            (is (nil? (:service ctx)))
            (is (= "01234567" (:release ctx)))
            (is (= "aaaaaaaaaaaa" (:current ctx)))
            (is (some #{"live=$(readlink /srv/myapp/live)"} (-> @calls :run first :command))))))
      (testing "standard: a rollback names no release"
        (is (nil? (:release (run-quietly plan/main (context :rollback true)))))))
    (testing "edge: a working tree with changes isn't released"
      (with-redefs [git/head (constantly (b/grab sha))
                    git/status (constantly (b/grab [" M src/a.clj"]))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"a release is a commit"
                              (run-quietly plan/main (context))))))
    (testing "edge: nothing to roll back to (previous is missing, or not a release)"
      (with-redefs [ssh/run (recording (atom {}) :run (partial host-answers {:previous ""}))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no previous release"
                              (run-quietly plan/main (context :rollback true))))))
    (testing "edge: an incomplete config says what is missing, before any login"
      (let [calls (atom {})]
        (with-redefs [ssh/run (recording calls :run (partial host-answers {}))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":kind must be.*\n.*:health must be"
                                (run-quietly plan/main (context :kind :jar :health "http://x"))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":domain must be"
                                (run-quietly plan/main (context :domain nil))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":current-link and :previous-link"
                                (run-quietly plan/main (context :previous-link "current"))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"give one of :identity"
                                (run-quietly plan/main (context :key-source "env:RELEASE_SSH_KEY"))))
          (is (empty? (:run @calls))))))))

(deftest build-stage
  (let [dir (.getCanonicalPath (io/file "."))
        jar (io/file dir "target/app-deploy-test/myapp.jar")]
    (testing "standard: the build's checks run, then the artifact is there"
      (let [calls (atom {})]
        (io/make-parents jar)
        (spit jar "jar")
        (try
          (with-redefs [checks/run (recording calls :checks (constantly {:build {:status :passed}}))]
            (run-quietly build/main (planned :dir dir :artifact "target/app-deploy-test/myapp.jar"))
            (is (= [:build] (map :id (-> @calls :checks first :checks)))))
          (finally (io/delete-file jar true)))))
    (testing "edge: no artifact after the build"
      (with-redefs [checks/run (constantly (b/grab {:build {:status :passed}}))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"isn't there after the build"
                              (run-quietly build/main (planned :dir dir :artifact "target/nothing.jar"))))))
    (testing "edge: a failed build fails the stage"
      (with-redefs [checks/run (failing (atom {}) :checks "check build failed")]
        (is (thrown? clojure.lang.ExceptionInfo (run-quietly build/main (planned :dir dir))))))
    (testing "standard: a rollback builds nothing"
      (let [calls (atom {})]
        (with-redefs [checks/run (recording calls :checks (constantly {}))]
          (run-quietly build/main (planned :rollback true))
          (is (empty? (:checks @calls))))))))

(deftest ship-stage
  (let [calls (atom {})]
    (with-redefs [ssh/rsync (recording calls :rsync (constantly []))
                  ssh/run (recording calls :run (constantly []))]
      (testing "standard: a file goes to its release folder under its own name, pinned"
        (let [ctx (planned)]
          (run-quietly ship/main ctx)
          (is (= {:sources [(str (:dir ctx) "/target/myapp.jar")]
                  :dest (str releases "/0123456789ab/myapp.jar") :mkpath true :host-key host-key}
                 (-> @calls :rsync first (select-keys [:sources :dest :mkpath :host-key]))))
          (is (= ["touch" (str releases "/0123456789ab")] (-> @calls :run first :command)))))
      (testing "standard: or under :as"
        (reset! calls {})
        (run-quietly ship/main (planned :as "app.jar"))
        (is (= (str releases "/0123456789ab/app.jar") (-> @calls :rsync first :dest))))
      (testing "standard: a folder goes as its files, removing what it no longer has"
        (reset! calls {})
        (let [ctx (planned :kind :folder :artifact "target/site")]
          (run-quietly ship/main ctx)
          (is (= {:sources [(str (:dir ctx) "/target/site/")] :dest (str releases "/0123456789ab/") :delete true}
                 (-> @calls :rsync first (select-keys [:sources :dest :delete]))))))
      (testing "standard: a rollback sends nothing"
        (reset! calls {})
        (run-quietly ship/main (planned :rollback true))
        (is (empty? @calls))))))

(deftest release-stage
  (testing "the links after a release"
    (is (= {:current "new" :previous "old"} (release/links {:release "new" :current "old" :previous "older"})))
    (is (= {:current "same" :previous "older"} (release/links {:release "same" :current "same" :previous "older"}))
        "the same release again: previous stays")
    (is (= {:current "older" :previous "old"} (release/links {:rollback true :current "old" :previous "older"}))
        "a rollback swaps them"))
  (let [calls (atom {})]
    (with-redefs [ssh/run (recording calls :run (constantly []))]
      (testing "standard: both links replaced in one step each, then the service restarted"
        (let [ctx (run-quietly release/main (planned))]
          (is (= [["ln" "-sfn" "0123456789ab" (str releases "/.current-new") "&&"
                   "mv" "-T" (str releases "/.current-new") (str releases "/current") "&&"
                   "ln" "-sfn" "aaaaaaaaaaaa" (str releases "/.previous-new") "&&"
                   "mv" "-T" (str releases "/.previous-new") (str releases "/previous")]
                  ["sudo" "systemctl" "restart" "myapp.service"]]
                 (mapv :command (:run @calls))))
          (is (= {:current "0123456789ab" :previous "aaaaaaaaaaaa"} (:linked ctx)))
          (is (= "aaaaaaaaaaaa" (:replaced ctx)))))
      (testing "standard: the links' names from the config; with no service, nothing restarts"
        (reset! calls {})
        (run-quietly release/main (planned :service nil :current-link "live" :previous-link "before"))
        (is (= 1 (count (:run @calls))))
        (is (= (str releases "/live") (-> @calls :run first :command (nth 8))))
        (is (= (str releases "/before") (-> @calls :run first :command (nth 18)))))
      (testing "standard: the first release replaces whatever the link held (e.g. a placeholder)"
        (reset! calls {})
        (run-quietly release/main (planned :current "/srv/placeholder" :previous nil))
        (is (= "/srv/placeholder" (-> @calls :run first :command (nth 12))))))))

(deftest verify-stage
  (let [ctx (planned :released "0123456789ab" :replaced "aaaaaaaaaaaa")]
    (testing "standard: healthy"
      (let [calls (atom {})]
        (with-redefs [http/wait (recording calls :http (constantly {:status 200}))]
          (is (:verified (run-quietly verify/main ctx)))
          (is (= ["https://myapp.example.com/healthz"] (map :url (:http @calls)))))))
    (testing "standard: the page must contain the text given"
      (let [calls (atom {})]
        (with-redefs [http/wait (recording calls :http (constantly {:status 200}))]
          (run-quietly verify/main (assoc ctx :health-contains "/app.css"))
          (is (= "/app.css" (-> @calls :http first :contains))))))
    (testing "edge: unhealthy: the old release is put back and the service restarted, and the stage fails"
      (let [calls (atom {})]
        (with-redefs [http/wait (failing calls :http "timed out")
                      ssh/run (recording calls :run (constantly []))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed its health check, so the release before it"
                                (run-quietly verify/main ctx)))
          (is (= ["ln" "-sfn" "aaaaaaaaaaaa"] (->> @calls :run first :command (take 3))))
          (is (= ["sudo" "systemctl" "restart" "myapp.service"]
                 (->> @calls :run first :command (take-last 4))))
          (is (= 2 (count (:http @calls))) "checked again after putting it back"))))))

(deftest prune-stage
  (testing "what is removed: beyond the newest kept, never the linked ones, only releases"
    (is (= ["222222222222" "444444444444"]
           (prune/to-remove ["current" "previous" "000000000000" "111111111111" "222222222222" "333333333333"
                             "444444444444" "notarelease"]
                            2 "000000000000" "333333333333" 12)))
    (is (= ["22222222"] (prune/to-remove ["00000000" "11111111" "22222222" "333333333333"] 2 "x" "y" 8))
        "a release is :release-length characters"))
  (let [calls (atom {})]
    (with-redefs [ssh/run (recording calls :run (partial host-answers
                                                         {:entries ["current" "previous" "0123456789ab"
                                                                    "aaaaaaaaaaaa" "bbbbbbbbbbbb" "cccccccccccc"]}))]
      (testing "standard: the old ones removed in the releases folder"
        (run-quietly prune/main (planned :keep-releases 2 :linked {:current "0123456789ab" :previous "aaaaaaaaaaaa"}))
        (is (= ["cd" releases "&&" "rm" "-rf" "--" "bbbbbbbbbbbb" "cccccccccccc"]
               (-> @calls :run last :command))))
      (testing "standard: nothing to remove, nothing removed"
        (reset! calls {})
        (run-quietly prune/main (planned :keep-releases 5 :linked {:current "0123456789ab" :previous "aaaaaaaaaaaa"}))
        (is (= 1 (count (:run @calls))))))))

(deftest a-run-here-pauses-before-the-release
  (is (= {:run ["app-deploy/01-plan" "app-deploy/02-build" "app-deploy/03-ship"]
          :held ["app-deploy/04-release" "app-deploy/05-verify" "app-deploy/06-prune"]}
         (flow/plan "app-deploy" nil nil))))
