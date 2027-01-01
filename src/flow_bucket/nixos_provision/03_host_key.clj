(ns flow-bucket.nixos-provision.03-host-key
  "Stage 3 of the nixos-provision flow: the new system's SSH host key, made here in a private temporary folder
   (its path goes in the context, never the key), and the age recipient sops encrypts the host's secrets for.
   A run again keeps the key it made, while the folder is there."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.sops.core :as sops]
            [fun-bucket.ssh.core :as ssh]))

(def ^:private key-in-files
  "Where the host key goes in the new system, under the folder nixos-anywhere copies to /."
  "etc/ssh/ssh_host_ed25519_key")

(defn- new-files-dir
  "A folder that isn't there yet, in the system's temporary folder: keygen makes it, private (700)."
  [host]
  (str (io/file (System/getProperty "java.io.tmpdir") (str "nixos-provision-" host "-" (random-uuid)))))

(defn- key-made?
  [files-dir]
  (and files-dir (.isFile (io/file files-dir key-in-files))))

(defn make-the-host-key
  [{:keys [host files-dir] :as ctx}]
  (log/step "make the host key, in a private temporary folder")
  (if (key-made? files-dir)
    (do (log/say {:trying "look for a host key an earlier run made"
                  :found (str "the key in " files-dir)
                  :so "keeping it: the host's recipient and pin stay the same"})
        ctx)
    (let [dir (new-files-dir host)]
      (log/call ssh/keygen {:path (str (io/file dir key-in-files)) :comment host}
                {:trying "look for a host key an earlier run made"
                 :found "none"
                 :so (str "making one in " dir " (private; only its path goes in the context)")})
      (assoc ctx :files-dir dir))))

(defn read-the-public-key
  [{:keys [files-dir] :as ctx}]
  (log/step "read its public part, the pin for SSH")
  (let [host-key (-> (io/file files-dir (str key-in-files ".pub"))
                     slurp
                     str/trim)]
    (log/say {:found host-key
              :so "after the install, SSH accepts only this key from the host"})
    (assoc ctx :host-key host-key)))

(defn derive-its-age-recipient
  [{:keys [files-dir] :as ctx}]
  (log/step "derive its age recipient, for .sops.yaml")
  (let [recipient (log/call sops/recipient {:public-key-file (str (io/file files-dir (str key-in-files ".pub")))}
                            {:trying "ssh-to-age on the public key"
                             :found str
                             :so "sops can encrypt the host's secrets for it (stage 04 checks whether it has any)"})]
    (assoc ctx :age-recipient recipient)))

(defn main
  [ctx]
  (-> ctx
      make-the-host-key
      read-the-public-key
      derive-its-age-recipient))
