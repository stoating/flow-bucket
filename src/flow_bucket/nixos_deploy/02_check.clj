(ns flow-bucket.nixos-deploy.02-check
  "Stage 2 of the nixos-deploy flow: the flake still checks, and the node's system builds. What is built here is
   what stage 5 checks the node now runs."
  (:require [flow-bucket.log :as log]
            [fun-bucket.nix.core :as nix]))

(defn- toplevel
  [node]
  (str ".#nixosConfigurations." node ".config.system.build.toplevel"))

(defn check-the-flake
  [{:keys [dir] :as ctx}]
  (log/step "check the flake (evaluated, not built)")
  (log/call nix/flake-check {:dir dir :no-build true}
            {:trying "nix flake check --no-build: every host, deploy node and check evaluates"
             :found "the flake evaluates"})
  ctx)

(defn- built
  [paths]
  (str "it builds: " (first paths)))

(defn build-the-system
  [{:keys [dir node] :as ctx}]
  (log/step (str "build " node "'s system"))
  (let [paths (log/call nix/build {:dir dir :installables [(toplevel node)] :stream true}
                        {:trying (str "nix build " (toplevel node) " (its output shows as it comes)")
                         :found built
                         :so "this is the system the deploy activates, and stage 5 checks the node runs"})]
    (assoc ctx :system (first paths))))

(defn main
  [ctx]
  (-> ctx
      check-the-flake
      build-the-system))
