(ns flow-bucket.app-deploy.01-plan
  "Stage 1 of the app-deploy flow: check the config, fill in its templates ({app} in :releases and :service), name
   the release (the commit's sha, cut to :release-length; a release is a commit, so the working tree must be clean),
   pin the host's key, log in once as the release user and see which release is live (:current-link) and which came
   before it (:previous-link). Changes nothing."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]
            [fun-bucket.ssh.core :as ssh]))

(def ^:private name-pattern
  "A name that goes into paths and host names: lower case, digits and -."
  #"[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

(def ^:private link-pattern
  "A symlink's name in the releases' folder."
  #"[A-Za-z0-9_-]+")

(def ^:private host-key-pattern
  #"ssh-[a-z0-9-]+ [A-Za-z0-9+/=]+( .*)?")

(defn release-pattern
  "A release's folder name: `length` hex characters of a sha."
  [length]
  (re-pattern (str "[0-9a-f]{" length "}")))

(defn- filled-string?
  [x]
  (and (string? x) (-> x str/blank? not)))

(defn- config-problems
  [{:keys [app kind build artifact as node domain host-key release-user releases service current-link previous-link
           release-length identity key-source health health-contains keep-releases rollback dir wait-timeout-minutes
           connect-timeout-seconds ship-timeout-minutes]}]
  (concat
   (when-not (and (string? app) (re-matches name-pattern app))
     [":app must name the app, e.g. \"myapp\" (lower case, digits and -)"])
   (when-not (#{:file :folder} kind)
     [":kind must be :file (the artifact is one file) or :folder (the artifact is a folder of files)"])
   (when-not (and (vector? build) (every? (fn [{:keys [id run]}] (and id (vector? run) (seq run))) build))
     [":build must be a vector of checks, each {:id :build :run [\"program\" \"arg\" ...]}"])
   (when-not (filled-string? artifact)
     [":artifact must be what the build makes: the file, or the folder"])
   (when-not (or (nil? as) (and (filled-string? as) (not (str/includes? as "/"))))
     [":as must be a file name (no /), or nil for the artifact's own"])
   (when-not (and (string? node) (re-matches name-pattern node))
     [":node must be the host, e.g. web-01"])
   (when-not (filled-string? domain)
     [":domain must be the domain the node is reached in: <node>.<domain>"])
   (when-not (and (string? host-key) (re-matches host-key-pattern (str/trim host-key)))
     [":host-key must be the node's SSH host key (ssh-ed25519 AAAA...), from a source you trust"])
   (when-not (filled-string? release-user)
     [":release-user must name who the flow logs in as"])
   (when-not (and (filled-string? releases) (str/starts-with? releases "/"))
     [":releases must be the releases' folder on the host, a full path (\"/var/lib/{app}/releases\")"])
   (when-not (or (nil? service) (filled-string? service))
     [":service must name the service to restart (\"{app}.service\"), or be nil"])
   (when-not (and (every? #(and (string? %) (re-matches link-pattern %)) [current-link previous-link])
                  (not= current-link previous-link))
     [":current-link and :previous-link must be two different names (letters, digits, _ and -)"])
   (when-not (and (int? release-length) (<= 7 release-length 40))
     [":release-length must be from 7 to 40 (characters of the commit's sha)"])
   (when-not (= 1 (count (filter filled-string? [identity key-source])))
     ["give one of :identity (the private key file here) or :key-source (where the key is, as \"source:key\")"])
   (when-not (and (filled-string? health) (str/starts-with? health "https://"))
     [":health must be the HTTPS address that answers 2xx when the app is up"])
   (when-not (or (nil? health-contains) (filled-string? health-contains))
     [":health-contains must be text, or nil"])
   (when-not (pos-int? keep-releases)
     [":keep-releases must be a whole number, 1 or more"])
   (when-not (boolean? rollback)
     [":rollback must be true or false"])
   (when-not (filled-string? dir)
     [":dir must be the repository's folder"])
   (when-not (every? pos-int? [wait-timeout-minutes connect-timeout-seconds ship-timeout-minutes])
     [":wait-timeout-minutes, :connect-timeout-seconds and :ship-timeout-minutes must be whole numbers"])))

(defn check-the-config
  [{:keys [app kind node domain] :as ctx}]
  (log/step "check the app-deploy config")
  (when-let [problems (seq (config-problems ctx))]
    (throw (ex-info (str/join "\n" problems) {})))
  (log/say {:found (str "a complete config: " app " (a " (name kind) ") on " node "." domain)
            :so (if (:rollback ctx)
                  (str "rolling " app " back to its previous release")
                  (str "building and releasing " app))})
  (assoc ctx :host-key (str/trim (:host-key ctx))))

(defn- at-home
  [path]
  (if (and path (str/starts-with? path "~/"))
    (str (System/getProperty "user.home") (subs path 1))
    path))

(defn- filled
  "`template` with {app} filled in."
  [template app]
  (some-> template (str/replace "{app}" app)))

(defn fill-in-the-paths
  [{:keys [app releases service identity dir] :as ctx}]
  (log/step "fill in the paths")
  (let [releases (filled releases app)
        service (filled service app)]
    (log/say {:found [(str "the releases are in " releases " on the host")
                      (if service
                        (str "the service " service " restarts after the switch")
                        "no service restarts after the switch")
                      (when identity (str "the SSH key to log in with is " (at-home identity)))]})
    (assoc ctx
           :identity (at-home identity)
           :dir (.getCanonicalPath (io/file dir))
           :releases releases
           :service service)))

(defn- changes-found
  [lines]
  (if (seq lines)
    (str (count lines) " local changes: " (log/listed lines))
    "a clean working tree"))

(defn name-the-release
  [{:keys [dir rollback release-length] :as ctx}]
  (log/step "name the release")
  (if rollback
    (do (log/say {:so "a rollback names no new release: it goes back to one the host has"})
        ctx)
    (let [sha (log/call git/head {:dir dir}
                        {:trying "the commit to release (git rev-parse HEAD)"
                         :found (fn [sha] (str "commit " sha))})
          changes (log/call git/status {:dir dir :untracked-files "no"}
                            {:trying "whether the working tree is clean"
                             :found changes-found})]
      (when (seq changes)
        (throw (ex-info "the working tree has changes: a release is a commit. Commit or stash them first." {})))
      (let [release (subs sha 0 release-length)]
        (log/say {:so (str "the release is " release)})
        (assoc ctx :commit sha :release release)))))

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity {:identity identity} {:key-source key-source}))

(defn- pinned
  [{:keys [release-user node domain host-key connect-timeout-seconds] :as ctx}]
  (assoc (key-access ctx)
         :host (str release-user "@" node "." domain)
         :host-key host-key
         :connect-timeout connect-timeout-seconds))

(defn- link
  "What the symlink `name` holds, from the lines `name=target` (nil for none)."
  [lines name]
  (some (fn [line]
          (when (str/starts-with? line (str name "="))
            (not-empty (subs line (inc (count name))))))
        lines))

(defn look-at-the-host
  [{:keys [releases rollback current-link previous-link release-length] :as ctx}]
  (log/step "log in once as the release user and look at the releases")
  (let [read-link (fn [link-name] ["echo" (str link-name "=$(readlink " releases "/" link-name ")")])
        lines (log/call ssh/run (assoc (pinned ctx)
                                       :command (concat (read-link current-link) [";"] (read-link previous-link)))
                        {:trying (str "ssh " (:host (pinned ctx)) ", pinned to the host key: read " current-link
                                      " and " previous-link)
                         :found (fn [lines]
                                  (str current-link " -> " (or (link lines current-link) "nothing") ", "
                                       previous-link " -> " (or (link lines previous-link) "nothing")))})
        current (link lines current-link)
        previous (link lines previous-link)]
    (when (and rollback (not (some->> previous (re-matches (release-pattern release-length)))))
      (throw (ex-info (str "there is no previous release to roll back to (" previous-link " -> "
                           (or previous "nothing") ")")
                      {})))
    (log/say {:so (if rollback
                    (str "the rollback makes " previous " current again, and " current " previous")
                    "the key and the pin work: the release can be sent")})
    (assoc ctx :current current :previous previous)))

(defn main
  [ctx]
  (-> ctx
      check-the-config
      fill-in-the-paths
      name-the-release
      look-at-the-host))
