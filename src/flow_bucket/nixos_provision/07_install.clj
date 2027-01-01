(ns flow-bucket.nixos-provision.07-install
  "Stage 7 of the nixos-provision flow: check the droplet isn't installed yet (root can log in: a NixOS host refuses
   root, so an existing host named by mistake is left alone, untouched), grow it to :install-size (CPU and RAM only:
   the disk stays that of :size, so stage 9 can shrink it back), then erase it and install the flake's NixOS on it,
   with the host key from stage 3 (nixos-anywhere, about ten minutes). An install that failed part
   way goes on with the phases it names: bb flow-run nixos-provision --from nixos-provision/07-install disko
   install reboot (kexec is done once the installer runs)."
  (:require [flow-bucket.log :as log]
            [fun-bucket.digitalocean.core :as ocean]
            [fun-bucket.nix.core :as nix]
            [fun-bucket.ssh.core :as ssh]))

(def ^:private known-phases
  #{"kexec" "disko" "install" "reboot"})

(defn- minutes
  [n]
  (* n 60 1000))

(defn- key-access
  "How SSH logs in: the private key file here, or where the key is (CI)."
  [{:keys [identity key-source]}]
  (if identity
    {:identity identity}
    {:key-source key-source}))

(defn- access
  [{:keys [credential-source]}]
  (if credential-source
    {:credential-source credential-source}
    {}))

(defn- act
  "Runs a droplet action and waits until it completed, saying so."
  [{:keys [droplet wait-timeout-minutes] :as ctx} {:keys [type size] :as action}]
  (let [started (log/call ocean/droplet-action (merge (access ctx) {:id (:id droplet)} action)
                          {:trying (str type (when size (str " to " size)) " droplet " (:id droplet))})]
    (log/call ocean/wait-for-action (assoc (access ctx) :id (:id started)
                                           :timeout-ms (minutes wait-timeout-minutes))
              {:trying (str "wait until action " (:id started) " (" type ") completes")
               :found (str type " completed")})))

(defn- root-at
  [{:keys [droplet]}]
  (str "root@" (:address droplet)))

(defn take-the-phases
  [ctx phases]
  (log/step "take the phases to run")
  (log/say {:found (if (seq phases) (str "the phases " (log/listed phases) " on the command line") "no phases given")})
  (when-let [unknown (seq (remove known-phases phases))]
    (throw (ex-info (str "not a phase of nixos-anywhere: " (vec unknown) "; they are kexec, disko, install, reboot")
                    {})))
  (log/say {:so (if (seq phases)
                  (str "running only " (log/listed phases) " (going on with an install that stopped part way)")
                  "running every phase: kexec, disko, install, reboot")})
  (if (seq phases)
    (assoc ctx :phases (vec phases))
    (dissoc ctx :phases)))

(defn- status-found
  [now]
  (str "droplet " (:id now) " is " (:status now) ", at " (:size_slug now)))

(defn- refusal
  [host address]
  (str "root can't log in to " address ", so nothing was changed: it is not erased. See the ssh error above; it is "
       "one of: the SSH key can't be used (\"Load key ...\": the key or the secret holding it is damaged; store it "
       "again from the file), the droplet wasn't created with this key's DigitalOcean key (:ssh-key), or it already "
       "runs NixOS, which refuses root (is " host " the host you meant?)."))

(defn check-it-is-not-installed
  [{:keys [host droplet wait-timeout-minutes] :as ctx}]
  (log/step "check the droplet is not installed yet (only a fresh one lets root in)")
  (let [answered (log/call ssh/wait (merge (key-access ctx)
                                           {:host (root-at ctx)
                                            :accept-new-host-key true
                                            :timeout-ms (minutes wait-timeout-minutes)})
                           {:trying (str "ssh " (root-at ctx) ", for up to " wait-timeout-minutes " minutes")
                            :found "root can log in: it is the fresh droplet, not yet installed"
                            :keep-going true})]
    (when (nil? answered)
      (throw (ex-info (refusal host (:address droplet)) {})))
    ctx))

(defn grow-for-the-installer
  [{:keys [droplet install-size wait-timeout-minutes] :as ctx}]
  (log/step (str "grow the droplet to " install-size " for the installer, CPU and RAM only (the disk is kept)"))
  (if (and install-size (not= install-size (:size droplet)))
    (let [now (log/call ocean/droplet (assoc (access ctx) :id (:id droplet))
                        {:trying (str "look at droplet " (:id droplet))
                         :found status-found
                         :so (str "growing it: the installer runs in RAM and needs more than "
                                  (:size droplet) " has")})]
      (when-not (= "off" (:status now))
        (act ctx {:type "shutdown"}))
      (act ctx {:type "resize" :size install-size :disk false})
      (act ctx {:type "power_on"})
      (log/call ocean/wait-for-droplet (assoc (access ctx) :id (:id droplet)
                                              :timeout-ms (minutes wait-timeout-minutes))
                {:trying (str "look at droplet " (:id droplet) " until it is active")
                 :found status-found})
      (assoc-in ctx [:droplet :size] install-size))
    (do (log/say {:found (str "droplet " (:id droplet) " is " (:size droplet))
                  :so (str "nothing to grow: " (if install-size "it is that size already" "no :install-size is set"))})
        ctx)))

(defn wait-for-ssh
  [{:keys [wait-timeout-minutes] :as ctx}]
  (log/step "wait until root can log in (the host key changes with the install: not pinned)")
  (log/call ssh/wait (merge (key-access ctx)
                            {:host (root-at ctx)
                             :accept-new-host-key true
                             :timeout-ms (minutes wait-timeout-minutes)})
            {:trying (str "ssh " (root-at ctx) " until it lets us in, for up to " wait-timeout-minutes " minutes")
             :found "root can log in"})
  ctx)

(defn install-nixos
  [{:keys [dir host files-dir phases install-timeout-minutes] :as ctx}]
  (log/step (str "erase the droplet and install " host " (nixos-anywhere)"))
  (log/call nix/anywhere (cond-> (merge (key-access ctx)
                                        {:dir dir
                                         :node host
                                         :target (root-at ctx)
                                         :extra-files files-dir
                                         :stream true
                                         :timeout-ms (minutes install-timeout-minutes)})
                           phases (assoc :phases phases))
            {:trying (str "nixos-anywhere onto " (root-at ctx) ", with the host key from " files-dir
                          " (about ten minutes, for up to " install-timeout-minutes "; its output shows as it comes)")
             :found (str host " is installed, and the droplet rebooted into it")
             :so "next: check the new system"})
  (assoc ctx :installed true))

(defn main
  [ctx & phases]
  (-> ctx
      (take-the-phases phases)
      check-it-is-not-installed
      grow-for-the-installer
      wait-for-ssh
      install-nixos))
