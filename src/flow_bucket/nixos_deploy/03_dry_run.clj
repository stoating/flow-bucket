(ns flow-bucket.nixos-deploy.03-dry-run
  "Stage 3 of the nixos-deploy flow: what activating the new system on the node would change (deploy-rs
   --dry-activate; for a rollback, the generation's own switch-to-configuration dry-activate: the units it would
   start, stop or restart), changing nothing. A run here pauses after it
   (04-deploy is marked :flow/pause); in a workflow, the deploy job waits for a second approval."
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

(defn show-what-the-rollback-would-change
  [{:keys [node generation] :as ctx}]
  (log/step (str "show what rolling " node " back to generation " generation " would change, changing nothing"))
  (let [activate (str profile "-" generation "-link/bin/switch-to-configuration")]
    (log/call ssh/run (assoc (pinned ctx) :command ["sudo" activate "dry-activate"] :stream true)
              {:trying (str "sudo " activate " dry-activate")
               :found (str "the dry run, above: each \"would ...\" line names units it would start, stop, "
                           "restart or reload; with none, none would")
               :so (str "nothing changed on " node ". Read it; the rollback is the next stage "
                        "(here: bb flow-run nixos-deploy --from nixos-deploy/04-deploy; "
                        "in a workflow: approve the deploy job)")}))
  ctx)

(defn show-what-the-deploy-would-change
  [{:keys [dir node domain host-key deploy-timeout-minutes] :as ctx}]
  (log/step (str "show what deploying " node " would change, changing nothing"))
  (log/call nix/deploy (merge (key-access ctx)
                              {:dir dir
                               :node node
                               :host-key host-key
                               :dry-activate true
                               :skip-checks true
                               :plain true
                               :stream true
                               :timeout-ms (* deploy-timeout-minutes 60 1000)})
            {:trying (str "deploy-rs --dry-activate to " node "." domain
                          " (copies the system there, activates nothing)")
             :found (str "the dry run, above: the paths it copied, and each \"would ...\" line names units it "
                         "would start, stop, restart or reload; with none, none would")
             :so (str "nothing changed on " node ". Read it; the deploy is the next stage "
                      "(here: bb flow-run nixos-deploy --from nixos-deploy/04-deploy; "
                      "in a workflow: approve the deploy job)")})
  ctx)

(defn show-what-would-change
  [ctx]
  (if (:rollback ctx)
    (show-what-the-rollback-would-change ctx)
    (show-what-the-deploy-would-change ctx)))

(defn main
  [ctx]
  (-> ctx
      show-what-would-change))
