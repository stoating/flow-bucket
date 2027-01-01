(ns flow-bucket.nixos-provision.04-host-config
  "Stage 4 of the nixos-provision flow: the host in the flake's hosts file. Nix reads the JSON: no Nix is written.
   :host-config says what it does with the entry:
   - :write (here): writes it and stages it in git, for you to commit and push;
   - :pr (a workflow's prepare part): writes it, commits it, pushes it to a branch and opens a pull request, which
     you merge before the install part;
   - :check (a workflow's install part): only checks the entry merged beforehand is the droplet's.
   When the host has a secrets file, .sops.yaml must name its recipient (added by hand: fb doesn't rewrite YAML),
   and the file is re-encrypted; a workflow doesn't provision such a host yet."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.git.core :as git]
            [fun-bucket.github.core :as github]
            [fun-bucket.sops.core :as sops]))

(def ^:private entry-keys
  "An entry's keys, in the order the file keeps them."
  ["domain" "address" "prefixLength" "gateway"])

(defn- entry
  [{:keys [domain droplet]}]
  {"domain" domain
   "address" (:address droplet)
   "prefixLength" (:prefix-length droplet)
   "gateway" (:gateway droplet)})

(defn- hosts-path
  [{:keys [dir hosts-file]}]
  (io/file dir hosts-file))

(defn- read-hosts
  [ctx]
  (json/read-str (slurp (hosts-path ctx))))

(defn- field-line
  [host-entry k]
  (str "    " (json/write-str k) ": " (json/write-str (get host-entry k))))

(defn- host-lines
  [hosts host]
  (let [host-entry (get hosts host)
        others (remove (set entry-keys) (sort (keys host-entry)))]
    (str "  " (json/write-str host) ": {\n"
         (->> (concat entry-keys others)
              (filter (partial contains? host-entry))
              (map (partial field-line host-entry))
              (str/join ",\n"))
         "\n  }")))

(defn- as-text
  "The hosts as the file keeps them: sorted by name, two spaces in, each entry's keys in the same order."
  [hosts]
  (str "{\n"
       (->> (sort (keys hosts))
            (map (partial host-lines hosts))
            (str/join ",\n"))
       "\n}\n"))

(defn- entry-text
  [{:strs [address prefixLength gateway domain]}]
  (str address "/" prefixLength " via " gateway ", domain " domain))

(defn- host-found
  [host hosts]
  (if-let [there (get hosts host)]
    (str host ": " (entry-text there))
    (str "no " host " (" (count hosts) " other hosts: " (log/listed (sort (keys hosts))) ")")))

(defn write-or-check-the-host
  [{:keys [host host-config hosts-file] :as ctx}]
  (log/step (str "the host in " hosts-file))
  (let [hosts (read-hosts ctx)
        wanted (entry ctx)
        there (get hosts host)]
    (log/say {:trying (str "look for " host " in " hosts-file)
              :found (host-found host hosts)})
    (cond
      (= wanted there)
      (log/say {:so "nothing to change: it is the droplet's"})

      (= :check host-config)
      (throw (ex-info (str hosts-file " must hold the droplet's entry, committed beforehand:\n"
                           (json/write-str {host wanted}))
                      {}))

      :else
      (do (spit (hosts-path ctx) (as-text (assoc hosts host wanted)))
          (log/say {:so (str (if there "updated" "added") " " host ": " (entry-text wanted)
                             " (Nix reads it from the JSON: no Nix is written)")})))
    (assoc ctx :entry-changed (not= wanted there))))

(defn check-the-secrets
  [{:keys [dir secrets-file age-recipient host host-config] :as ctx}]
  (log/step "check the host's secrets, when it has any")
  (let [secrets (io/file dir secrets-file)
        sops-config (io/file dir ".sops.yaml")
        looking (str "look for " secrets-file)]
    (cond
      (not (.isFile secrets))
      (do (log/say {:trying looking
                    :found (str "no " secrets-file)
                    :so "the host has no secrets: .sops.yaml needs nothing"})
          (assoc ctx :secrets nil))

      (= :pr host-config)
      (do (log/say {:trying looking
                    :found secrets-file})
          (throw (ex-info (str host " has secrets (" secrets-file "): a workflow can't provision it yet, as its "
                               "host key is made in the install part, after the pull request. Provision it here.")
                          {})))

      (not (and (.isFile sops-config) (str/includes? (slurp sops-config) age-recipient)))
      (do (log/say {:trying looking
                    :found (str secrets-file ", but .sops.yaml doesn't name the host's recipient")})
          (throw (ex-info (str ".sops.yaml must name the host's recipient before " secrets-file " is re-encrypted. "
                               "Add it by hand, then run this stage again:\n"
                               "  keys:   - &" host " " age-recipient "\n"
                               "  and *" host " under the creation rule for " secrets-file)
                          {})))

      (= :check host-config)
      (do (log/say {:trying looking
                    :found (str secrets-file ", and .sops.yaml names the host")
                    :so "a workflow re-encrypts nothing"})
          (assoc ctx :secrets nil))

      :else
      (do (log/say {:trying looking
                    :found (str secrets-file ", and .sops.yaml names the host")})
          (log/call sops/updatekeys {:dir dir :files [secrets-file]}
                    {:trying (str "re-encrypt " secrets-file " for it")
                     :found "re-encrypted"})
          (assoc ctx :secrets secrets-file)))))

(defn stage-the-changes
  [{:keys [dir hosts-file secrets host-config] :as ctx}]
  (log/step "stage the changes in git, for you to commit")
  (if (= :check host-config)
    (do (log/say {:so "nothing to stage: the install part changes no files"})
        ctx)
    (let [paths (cond-> [hosts-file] secrets (conj secrets ".sops.yaml"))]
      (log/call git/add {:paths paths :dir dir}
                {:trying (str "git add " (log/listed paths))
                 :so (if (= :pr host-config)
                       (str "staged " (log/listed paths) "; committing it for the pull request next")
                       (str "staged " (log/listed paths) "; the flow never commits here: you do, after the install"))})
      (assoc ctx :staged paths))))

(defn- with-host
  [host text]
  (str/replace text "{host}" host))

(defn- pr-body
  [{:keys [host domain droplet price region hosts-file]}]
  (str "The nixos-provision flow created the droplet for **" host "." domain "** and adds it to `" hosts-file "`.\n\n"
       "| | |\n|---|---|\n"
       "| droplet | " (:id droplet) " |\n"
       "| region | " region " |\n"
       "| address | " (:address droplet) "/" (:prefix-length droplet) " via " (:gateway droplet) " |\n"
       "| size | " (:size droplet) ", $" (:final price) "/mo (running now) |\n\n"
       "Merge it, then run the provision workflow again with `part: install` for " host ": it installs NixOS on "
       "the droplet (which erases it), checks it, and shrinks it to its size. Closing this instead leaves the "
       "droplet running: delete it by hand."))

(defn- opened
  [pull]
  (str "pull request #" (:number pull) ": " (:html_url pull)))

(defn- pr-found
  [pulls]
  (if-let [pull (first pulls)]
    (str "an open " (opened pull))
    "no open pull request for it"))

(defn- repository-found
  [{:keys [repository url]}]
  (str repository (when url (str ", run " url))))

(defn open-the-pull-request
  [{:keys [dir host host-config pr committer entry-changed] :as ctx}]
  (log/step "commit the entry and open a pull request for it")
  (if-not (= :pr host-config)
    (do (log/say {:so "no pull request: only the workflow's prepare part (:host-config :pr) opens one"})
        ctx)
    (let [branch (with-host host (:branch pr))
          title (with-host host (:title pr))
          source (log/call github/run-info {} {:trying "read the repository and run this is"
                                              :found repository-found})
          repository (:repository source)
          owner (first (str/split repository #"/"))]
      (when-not (:url source)
        (throw (ex-info ":host-config :pr opens a pull request from a workflow run: here, use :write" {})))
      (if entry-changed
        (do (log/call git/commit {:message [title (str "Added by the nixos-provision flow, run " (:url source))]
                                  :committer committer :dir dir}
                      {:trying (str "commit it as " (:name committer))})
            (log/call git/push {:remote "origin" :branch (str "HEAD:refs/heads/" branch) :force true :dir dir}
                      {:trying (str "push it to the branch " branch " (replacing an earlier run's)")
                       :found "pushed"}))
        (log/say {:so (str "nothing to commit: this checkout holds the entry already; " branch " is left as it is")}))
      (let [open (log/call github/api {:path (str "/repos/" repository "/pulls?state=open&head=" owner ":" branch)}
                           {:trying (str "look for an open pull request from " branch)
                            :found pr-found})
            pull (or (first open)
                     (log/call github/api {:path (str "/repos/" repository "/pulls")
                                           :method "POST"
                                           :body (json/write-str {:title title :head branch :base (:base pr)
                                                                  :body (pr-body ctx)})}
                               {:trying (str "open a pull request from " branch " into " (:base pr))
                                :found opened}))]
        (log/say {:so (str "merge it, then run the install part: until then the droplet waits, at $"
                           (-> ctx :price :final) "/mo")})
        (assoc ctx :pull-request {:number (:number pull) :url (:html_url pull) :branch branch})))))

(defn main
  [ctx]
  (-> ctx
      write-or-check-the-host
      check-the-secrets
      stage-the-changes
      open-the-pull-request))
