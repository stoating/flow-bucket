(ns flow-bucket.nixos-deploy.04-deploy
  "Stage 4 of the nixos-deploy flow: activate the new system on the node with deploy-rs. With magic rollback (the
   default), the node goes back to its old system by itself when the new one can't confirm it is still reachable
   (broken SSH or networking). For a rollback (:rollback), switch the node's system profile to the generation stage
   2 found and activate it (no deploy-rs, so no magic rollback: that generation ran before; the boot menu still
   lists the others). A run here pauses before this stage (:flow/pause), after the dry run."
  (:require [flow-bucket.log :as log]
            [fun-bucket.nix.core :as nix]
            [fun-bucket.ssh.core :as ssh]))

(def ^:private profile
  "/nix/var/nix/profiles/system")

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity
    {:identity identity}
    {:key-source key-source}))

(defn- pinned
  [{:keys [deploy-user node domain host-key] :as ctx}]
  (assoc (key-access ctx) :host (str deploy-user "@" node "." domain) :host-key host-key))

(defn roll-back
  [{:keys [node generation system deploy-timeout-minutes] :as ctx}]
  (log/step (str "roll " node " back to generation " generation))
  (log/call ssh/run (assoc (pinned ctx)
                           :command ["sudo" "nix-env" "-p" profile "--switch-generation" (str generation)])
            {:trying (str "point " profile " at generation " generation " (the boot default follows)")
             :found (str "the profile is at generation " generation)})
  (log/call ssh/run (assoc (pinned ctx)
                           :command ["sudo" (str profile "/bin/switch-to-configuration") "switch"]
                           :stream true
                           :timeout-ms (* deploy-timeout-minutes 60 1000))
            {:trying (str "activate it: switch-to-configuration switch (" system ")")
             :found "activated"
             :so (str "checking it next. Git still holds the config rolled back from: revert that commit, or the next "
                      "deploy brings it back")})
  (assoc ctx :deployed true))

(defn deploy-the-system
  [{:keys [dir node domain host-key magic-rollback deploy-timeout-minutes system] :as ctx}]
  (log/step (str "deploy " node " (deploy-rs)"))
  (log/call nix/deploy (merge (key-access ctx)
                              {:dir dir
                               :node node
                               :host-key host-key
                               :magic-rollback magic-rollback
                               :skip-checks true
                               :plain true
                               :stream true
                               :timeout-ms (* deploy-timeout-minutes 60 1000)})
            {:trying (str "deploy-rs to " node "." domain
                          (if magic-rollback ", with magic rollback" ", without magic rollback")
                          ": " system)
             :found "deployed: the node activated the new system and confirmed it is reachable"
             :so "checking it next"})
  (assoc ctx :deployed true))

(defn- deploy-or-roll-back
  [ctx]
  (if (:rollback ctx)
    (roll-back ctx)
    (deploy-the-system ctx)))

(defn ^:flow/pause main
  [ctx]
  (-> ctx
      deploy-or-roll-back))
