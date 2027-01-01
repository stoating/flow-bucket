(ns flow-bucket.nixos-provision.10-finish
  "Stage 10 of the nixos-provision flow: delete the private folder with the host key (the host has it now), and
   say what was made: the address, the host key, the age recipient, what to commit, what it costs."
  (:require [clojure.java.io :as io]
            [flow-bucket.log :as log]))

(defn- delete-tree
  [file]
  (when (.isDirectory file)
    (run! delete-tree (.listFiles file)))
  (io/delete-file file true))

(defn delete-the-private-folder
  [{:keys [files-dir] :as ctx}]
  (log/step "delete the private folder with the host key")
  (when files-dir
    (delete-tree (io/file files-dir)))
  (log/say (if files-dir
             {:found (str "the private folder " files-dir)
              :so "deleted it: the host keeps its key, and no copy is left here"}
             {:found "no private folder in the context"
              :so "nothing to delete"}))
  (dissoc ctx :files-dir))

(defn say-what-was-made
  [{:keys [host domain droplet host-key age-recipient staged price] :as ctx}]
  (log/step "say what was made")
  (log/say {:found [(str host "." domain " is running NixOS: droplet " (:id droplet) " at " (:address droplet) ", "
                         (:size droplet) ", $" (if (= (:size droplet) (:size ctx)) (:final price) (:install price))
                         "/mo")
                    (str "its host key: " host-key)
                    (str "its age recipient: " age-recipient)]
            :so (str "commit and push " (log/listed (or staged ["nothing (the flake held the host already)"]))
                     " in the flake; from then on, fb nix deploy " host " manages it")})
  ctx)

(defn main
  [ctx]
  (-> ctx
      delete-the-private-folder
      say-what-was-made))
