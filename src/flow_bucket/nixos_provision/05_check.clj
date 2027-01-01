(ns flow-bucket.nixos-provision.05-check
  "Stage 5 of the nixos-provision flow: the flake still checks, the new host's system builds, and the change to
   the flake, shown. A run here pauses after it (06-dns is marked :flow/pause): nothing is erased until you have
   read it and go on with bb flow-run nixos-provision --from nixos-provision/06-dns."
  (:require [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]
            [fun-bucket.nix.core :as nix]))

(defn- toplevel
  [host]
  (str ".#nixosConfigurations." host ".config.system.build.toplevel"))

(defn check-the-flake
  [{:keys [dir host] :as ctx}]
  (log/step "check the flake (evaluated, not built)")
  (log/call nix/flake-check {:dir dir :no-build true}
            {:trying (str "nix flake check --no-build: every host and check evaluates, " host " included")
             :found "the flake evaluates"})
  ctx)

(defn- built
  [paths]
  (str "it builds: " (first paths)))

(defn build-the-system
  [{:keys [dir host] :as ctx}]
  (log/step (str "build " host "'s system"))
  (let [paths (log/call nix/build {:dir dir :installables [(toplevel host)] :stream true}
                        {:trying (str "nix build " (toplevel host) " (its output shows as it comes)")
                         :found built
                         :so "this is the system the install puts on the droplet"})]
    (assoc ctx :system (first paths))))

(defn- change-found
  [lines]
  (if (seq lines)
    (str "the staged change, " (count lines) " lines:")
    "nothing staged: the flake already held the host"))

(defn show-the-change
  [{:keys [dir] :as ctx}]
  (log/step "show the staged change to the flake")
  (let [lines (log/call git/diff {:dir dir :staged true}
                        {:trying "git diff --staged"
                         :found change-found})]
    (run! println lines))
  (log/say {:so (str "nothing has been erased yet. Read the change; the install starts with "
                     "bb flow-run nixos-provision --from nixos-provision/06-dns")})
  ctx)

(defn main
  [ctx]
  (-> ctx
      check-the-flake
      build-the-system
      show-the-change))
