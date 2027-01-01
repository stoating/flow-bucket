(ns flow-bucket.nixos-deploy.02-check
  "Stage 2 of the nixos-deploy flow: the system to put on the node. To deploy (:rollback false): the flake still
   checks, and the node's system builds. To roll back (:rollback true, or a generation's number): the generation
   to go back to, from the node's own list (it keeps its last 5); nothing is built. Either way, :system is what
   stage 5 checks the node then runs."
  (:require [flow-bucket.log :as log]
            [fun-bucket.nix.core :as nix]
            [fun-bucket.ssh.core :as ssh]))

(def ^:private generation-pattern
  "A line of nix-env --list-generations:   41   2027-01-01 18:44:29   (current)"
  #"\s*(\d+)\s+(\S+\s+\S+)\s*(\(current\))?\s*")

(def profile
  "The node's system profile: its generations are profile-<n>-link beside it."
  "/nix/var/nix/profiles/system")

(defn- toplevel
  [node]
  (str ".#nixosConfigurations." node ".config.system.build.toplevel"))

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity
    {:identity identity}
    {:key-source key-source}))

(defn- pinned
  [{:keys [deploy-user node domain host-key] :as ctx}]
  (assoc (key-access ctx) :host (str deploy-user "@" node "." domain) :host-key host-key))

(defn check-the-flake
  [{:keys [dir rollback] :as ctx}]
  (log/step "check the flake (evaluated, not built)")
  (if rollback
    (log/say {:so "nothing to check: a rollback uses a system the node ran before"})
    (log/call nix/flake-check {:dir dir :no-build true}
              {:trying "nix flake check --no-build: every host, deploy node and check evaluates"
               :found "the flake evaluates"}))
  ctx)

(defn- built
  [paths]
  (str "it builds: " (first paths)))

(defn- parsed-generation
  [line]
  (when-let [[_ number date current] (re-matches generation-pattern line)]
    {:number (parse-long number) :date date :current (some? current)}))

(defn- generation-text
  [{:keys [number date current]}]
  (str number " (" date (when current ", current") ")"))

(defn- generations-found
  [lines]
  (str "its generations: " (log/listed (map generation-text (keep parsed-generation lines)))))

(defn- earlier?
  [current {:keys [number]}]
  (< number current))

(defn- numbered?
  [wanted {:keys [number]}]
  (= wanted number))

(defn- target-of
  "The generation to go back to: the one before the current, or the one asked for; nil when there is none."
  [rollback generations]
  (let [current (:number (first (filter :current generations)))]
    (if (true? rollback)
      (->> generations (filter (partial earlier? current)) (sort-by :number) last)
      (->> generations (filter (partial numbered? rollback)) first))))

(def ^:private version-file
  "A file every NixOS system holds: resolved through a generation's link, it leads to the system itself, past
   deploy-rs's activatable wrapper (which the link points at), the same path /run/current-system does."
  "/nixos-version")

(defn- system-of
  [resolved]
  (subs resolved 0 (- (count resolved) (count version-file))))

(defn- path-found
  [lines]
  (str "its system: " (system-of (first lines))))

(defn find-the-generation
  [{:keys [node rollback] :as ctx}]
  (log/step (str "find the generation to roll " node " back to"))
  ;; sudo: nix-env takes the profile's lock, which only root can
  (let [generations (->> (log/call ssh/run (assoc (pinned ctx)
                                                  :command ["sudo" "nix-env" "-p" profile "--list-generations"])
                                   {:trying (str "sudo nix-env -p " profile " --list-generations")
                                    :found generations-found})
                         (keep parsed-generation))
        target (target-of rollback generations)]
    (when-not target
      (throw (ex-info (str "no generation to roll back to: " (if (true? rollback) "none before the current one"
                                                                 (str "no generation " rollback))
                           " on " node " (it keeps its last 5)")
                      {})))
    (when (:current target)
      (throw (ex-info (str "generation " (:number target) " is the current one: nothing to roll back") {})))
    (let [link (str profile "-" (:number target) "-link")
          resolved (first (log/call ssh/run (assoc (pinned ctx) :command ["readlink" "-f" (str link version-file)])
                                    {:trying (str "readlink -f " link version-file " (the system, past deploy-rs's "
                                                  "wrapper)")
                                     :found path-found
                                     :so (str "rolling back to generation " (generation-text target))}))]
      (when-not (and resolved (.endsWith ^String resolved version-file))
        (throw (ex-info (str "generation " (:number target) " has no " version-file ": is it a NixOS system?") {})))
      (assoc ctx :system (system-of resolved) :generation (:number target)))))

(defn build-the-system
  [{:keys [dir node rollback] :as ctx}]
  (if rollback
    (find-the-generation ctx)
    (do (log/step (str "build " node "'s system"))
        (let [paths (log/call nix/build {:dir dir :installables [(toplevel node)] :stream true}
                              {:trying (str "nix build " (toplevel node) " (its output shows as it comes)")
                               :found built
                               :so "this is the system the deploy activates, and stage 5 checks the node runs"})]
          (assoc ctx :system (first paths))))))

(defn main
  [ctx]
  (-> ctx
      check-the-flake
      build-the-system))
