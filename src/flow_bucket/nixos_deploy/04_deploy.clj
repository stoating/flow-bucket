(ns flow-bucket.nixos-deploy.04-deploy
  "Stage 4 of the nixos-deploy flow: activate the new system on the node with deploy-rs. With magic rollback (the
   default), the node goes back to its old system by itself when the new one can't confirm it is still reachable
   (broken SSH or networking). A run here pauses before this stage (:flow/pause), after the dry run."
  (:require [flow-bucket.log :as log]
            [fun-bucket.nix.core :as nix]))

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity
    {:identity identity}
    {:key-source key-source}))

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

(defn ^:flow/pause main
  [ctx]
  (-> ctx
      deploy-the-system))
