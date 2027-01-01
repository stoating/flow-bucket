(ns flow-bucket.app-deploy.06-prune
  "Stage 6 of the app-deploy flow: remove old releases from the host, keeping the newest :keep-releases, and always
   the ones current and previous point at. Only folders named like a release are ever removed."
  (:require [flow-bucket.log :as log]
            [fun-bucket.ssh.core :as ssh]))

(defn- key-access
  [{:keys [identity key-source]}]
  (if identity {:identity identity} {:key-source key-source}))

(defn- pinned
  [{:keys [release-user node domain host-key connect-timeout-seconds] :as ctx}]
  (assoc (key-access ctx)
         :host (str release-user "@" node "." domain)
         :host-key host-key
         :connect-timeout connect-timeout-seconds))

(defn to-remove
  "Of `newest-first` (the releases folder's entries, newest first), the releases to remove: beyond the newest
   `keep`, never `current` or `previous`, and only names of releases (`release-length` hex characters)."
  [newest-first keep current previous release-length]
  (let [pattern (re-pattern (str "[0-9a-f]{" release-length "}"))
        releases (filter #(re-matches pattern %) newest-first)]
    (vec (remove #{current previous} (drop keep releases)))))

(defn- entries-found
  [lines]
  (str (count lines) " entries"))

(defn remove-old-releases
  [{:keys [releases keep-releases linked release-length] :as ctx}]
  (log/step "remove old releases")
  (let [{:keys [current previous]} linked
        entries (log/call ssh/run (assoc (pinned ctx) :command ["ls" "-1t" releases])
                          {:trying (str "list " releases ", newest first")
                           :found entries-found})
        old (to-remove entries keep-releases current previous release-length)]
    (if (empty? old)
      (log/say {:so (str "nothing to remove: at most " keep-releases " releases besides the live one and the one before")})
      (log/call ssh/run (assoc (pinned ctx) :command (into ["cd" releases "&&" "rm" "-rf" "--"] old))
                {:trying (str "remove " (log/listed old))
                 :found (str (count old) " old releases removed")}))
    ctx))

(defn main
  [ctx]
  (-> ctx
      remove-old-releases))
