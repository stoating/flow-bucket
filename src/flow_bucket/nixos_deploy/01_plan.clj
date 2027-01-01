(ns flow-bucket.nixos-deploy.01-plan
  "Stage 1 of the nixos-deploy flow: take the node, check the config, pin the node's host key (committed in the
   config, never taken from a scan), and log in once as the deploy user with it. Changes nothing."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.ssh.core :as ssh]))

(def ^:private node-pattern
  "A node's name, a DNS label: fra1-01."
  #"[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

(def ^:private host-key-pattern
  "An SSH public key, its comment optional: ssh-ed25519 AAAAC3..."
  #"ssh-[a-z0-9-]+ [A-Za-z0-9+/=]+( .*)?")

(defn- filled-string?
  [x]
  (and (string? x) (-> x str/blank? not)))

(defn- config-problems
  [{:keys [node domain deploy-user identity key-source host-keys sites dir rollback deploy-timeout-minutes
           wait-timeout-minutes connect-timeout-seconds]}]
  (concat
   (when-not (and (string? node) (re-matches node-pattern node))
     ["the node to deploy, e.g. fra1-01: give it as the stage's argument, or :node (lower case, digits and -)"])
   (when-not (filled-string? domain)
     [":domain must be the domain the node is reached in: <node>.<domain>"])
   (when-not (filled-string? deploy-user)
     [":deploy-user must name who the flow logs in as (the node's sshUser)"])
   (when-not (= 1 (count (filter filled-string? [identity key-source])))
     ["give one of :identity (the private key file here) or :key-source (where the key is, as \"source:key\")"])
   (when-not (map? host-keys)
     [":host-keys must be a map of node to its SSH host key"])
   (when-not (map? sites)
     [":sites must be a map of node to the HTTPS addresses that must answer"])
   (when-not (filled-string? dir)
     [":dir must be the nixos flake's folder"])
   (when-not (or (boolean? rollback) (pos-int? rollback))
     [":rollback must be false (deploy), true (the previous generation) or a generation's number"])
   (when-not (every? pos-int? [deploy-timeout-minutes wait-timeout-minutes connect-timeout-seconds])
     [":deploy-timeout-minutes, :wait-timeout-minutes and :connect-timeout-seconds must be whole numbers"])))

(defn take-the-node
  [ctx node]
  (log/step "take the node to deploy")
  (let [chosen (or node (:node ctx))]
    (log/say {:found (if node
                       (str "the node " node ", given to the stage")
                       (str "the node " chosen ", from the config (:node)"))})
    (assoc ctx :node chosen)))

(defn check-the-config
  [{:keys [node domain dir] :as ctx}]
  (log/step "check the nixos-deploy config")
  (when-let [problems (seq (config-problems ctx))]
    (-> (str/join "\n" problems)
        (ex-info {})
        throw))
  (log/say {:found (str "a complete config for " node "." domain ", in the flake at "
                        (.getCanonicalPath (io/file dir)))
            :so (case (:rollback ctx)
                  false "deploying the flake's system"
                  true (str "rolling " node " back to its previous generation")
                  (str "rolling " node " back to generation " (:rollback ctx)))})
  ctx)

(defn- at-home
  "~/.ssh/key as a full path."
  [path]
  (if (and path (str/starts-with? path "~/"))
    (str (System/getProperty "user.home") (subs path 1))
    path))

(defn fill-in-the-paths
  [{:keys [identity] :as ctx}]
  (log/step "fill in the paths")
  (when identity
    (log/say {:found (str "the SSH key to log in with is " (at-home identity))}))
  (assoc ctx :identity (at-home identity)))

(defn pin-the-host-key
  [{:keys [node host-keys] :as ctx}]
  (log/step "pin the node's host key")
  (let [host-key (some-> (get host-keys node) str/trim)]
    (when-not (and host-key (re-matches host-key-pattern host-key))
      (throw (ex-info (str "no host key for " node " in :host-keys. Add its SSH host key to the config, taken from a "
                           "source you trust (provision's last stage prints it; or ssh-keyscan -t ed25519 from a "
                           "network you trust, checked against the DigitalOcean console): "
                           "{\"" node "\" \"ssh-ed25519 AAAA...\"}")
                      {})))
    (log/say {:found (str node "'s host key: " host-key)
              :so "SSH accepts only this key from the node, every time the flow connects"})
    (assoc ctx :host-key host-key)))

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity
    {:identity identity}
    {:key-source key-source}))

(defn- user-at
  [{:keys [deploy-user node domain]}]
  (str deploy-user "@" node "." domain))

(defn- answered
  [lines]
  (str "logged in; the node says it is " (first lines)))

(defn log-in-once
  [{:keys [node] :as ctx}]
  (log/step "log in once as the deploy user")
  (log/call ssh/run (merge (key-access ctx)
                           {:host (user-at ctx)
                            :host-key (:host-key ctx)
                            :command ["hostname"]
                            :connect-timeout (:connect-timeout-seconds ctx)})
            {:trying (str "ssh " (user-at ctx) " -- hostname, pinned to the host key")
             :found answered
             :so (str "the key and the pin work: " node " can be deployed")})
  ctx)

(defn main
  [ctx & [node]]
  (-> ctx
      (take-the-node node)
      check-the-config
      fill-in-the-paths
      pin-the-host-key
      log-in-once))
