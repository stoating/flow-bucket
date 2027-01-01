(ns flow-bucket.nixos-provision.01-plan
  "Stage 1 of the nixos-provision flow: check the config, the DigitalOcean token, the region (the first of :region
   and :fallback-regions that offers the sizes), the SSH key root will log in with, and that the host is new (or
   to be adopted). Changes nothing."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.digitalocean.core :as ocean]))

(def ^:private host-pattern
  "A host's name, a DNS label: fra1-02."
  #"[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

(def ^:private domain-pattern
  "A domain: stoating.com."
  #"[a-z0-9-]+(\.[a-z0-9-]+)+")

(def ^:private public-key-pattern
  "An SSH public key's type and key, without its comment: ssh-ed25519 AAAAC3..."
  #"(\S+)\s+(\S+).*")

(defn- filled-string?
  [x]
  (and (string? x) (-> x str/blank? not)))

(defn- config-problems
  [{:keys [host domain region fallback-regions size image tags ssh-key identity key-source dir hosts-file host-fields
           secrets-file sops-config dns-ttl host-config admin-user sites install-size install-timeout-minutes
           wait-timeout-minutes]}]
  (concat
   (when-not (and (string? host) (re-matches host-pattern host))
     ["the context needs :host, the new host's name, e.g. \"fra1-02\" (lower case, digits and -)"])
   (when-not (and (string? domain) (re-matches domain-pattern domain))
     [":domain must be the domain the host's A record goes in, e.g. \"stoating.com\""])
   (when-not (every? filled-string? [region size image])
     [":region, :size and :image must name the droplet's, e.g. \"fra1\", \"s-1vcpu-2gb\", \"ubuntu-24-04-x64\""])
   (when-not (and (vector? fallback-regions) (every? filled-string? fallback-regions))
     [":fallback-regions must be a vector of regions to try when :region doesn't offer the sizes, e.g. [\"ams3\"]"])
   (when-not (and (vector? tags) (every? filled-string? tags))
     [":tags must be a vector of the droplet's tags"])
   (when-not (filled-string? ssh-key)
     ["the context needs :ssh-key, the name of the DigitalOcean SSH key root logs in with"])
   (when-not (= 1 (count (filter filled-string? [identity key-source])))
     ["give one of :identity (the private key file here) or :key-source (where the key is, as \"source:key\")"])
   (when-not (every? filled-string? [dir hosts-file sops-config admin-user])
     [":dir, :hosts-file, :sops-config and :admin-user must not be blank"])
   (when-not (and (map? host-fields) (= #{:domain :address :prefix-length :gateway} (set (keys host-fields)))
                  (every? filled-string? (vals host-fields)))
     [":host-fields must give the JSON key of each of :domain, :address, :prefix-length and :gateway"])
   (when-not (or (nil? secrets-file) (filled-string? secrets-file))
     [":secrets-file must be a path (\"secrets/{host}.yaml\"), or nil"])
   (when-not (pos-int? dns-ttl)
     [":dns-ttl must be whole seconds"])
   (when-not (#{:write :pr :check} host-config)
     [":host-config must be :write (here), :pr (a workflow's prepare part: a pull request) or :check (its install part)"])
   (when-not (and (vector? sites) (every? filled-string? sites))
     [":sites must be a vector of HTTPS addresses"])
   (when-not (or (nil? install-size) (filled-string? install-size))
     [":install-size must be nil or a size, e.g. \"s-1vcpu-2gb\""])
   (when-not (every? pos-int? [install-timeout-minutes wait-timeout-minutes])
     [":install-timeout-minutes and :wait-timeout-minutes must be whole minutes"])))

(defn- config-found
  [{:keys [host domain dir host-config hosts-file]}]
  (str "a complete config for " host "." domain ", in the flake at " (.getCanonicalPath (io/file dir))
       " (" hosts-file " is " (if (= :write host-config) "written here" "only checked") ")"))

(defn check-the-config
  [ctx]
  (log/step "check the nixos-provision config")
  (when-let [problems (seq (config-problems ctx))]
    (-> (str/join "\n" problems)
        (ex-info {})
        throw))
  (log/say {:found (config-found ctx)
            :so "checking DigitalOcean next"})
  ctx)

(defn- at-home
  "~/.ssh/key as a full path: the flow reads the key's .pub itself."
  [path]
  (if (and path (str/starts-with? path "~/"))
    (str (System/getProperty "user.home") (subs path 1))
    path))

(defn fill-in-the-paths
  [{:keys [host identity secrets-file] :as ctx}]
  (log/step "fill in the paths")
  (let [filled {:identity (at-home identity)
                :secrets-file (some-> secrets-file (str/replace "{host}" host))}]
    (log/say {:found [(if (:secrets-file filled)
                        (str "the host's secrets, if it has any, would be in " (:secrets-file filled))
                        "no :secrets-file: the host's secrets aren't checked")
                      (when identity (str "the SSH key to log in with is " (:identity filled)))]})
    (merge ctx filled)))

(defn- access
  "What every DigitalOcean call takes: where the token is, when the config says."
  [{:keys [credential-source]}]
  (if credential-source
    {:credential-source credential-source}
    {}))

(defn- account-found
  [account]
  (str "the account is " (:status account) ", and may have " (:droplet_limit account) " droplets"))

(defn check-the-token
  [{:keys [credential-source] :as ctx}]
  (log/step "check the DigitalOcean token")
  (let [account (log/call ocean/account (access ctx)
                          {:trying (str "ask DigitalOcean whose token it is (from "
                                        (or credential-source "DIGITALOCEAN_TOKEN") ")")
                           :found account-found})]
    (when-not (= "active" (:status account))
      (throw (ex-info (str "the DigitalOcean account is " (:status account) ", not active") {})))
    (log/say {:so "the token works: going on"})
    ctx))

(defn- named-size
  [wanted size]
  (= wanted (:slug size)))

(defn- offered
  "The size, when it is offered in the region: {:slug :price-monthly :memory :disk}."
  [sizes slug region]
  (let [size (->> sizes (filter (partial named-size slug)) first)]
    (when (and size (:available size) (some #{region} (:regions size)))
      {:slug slug :price-monthly (:price_monthly size) :memory (:memory size) :disk (:disk size)})))

(defn- offers-the-sizes?
  "Whether the region offers the size, and the install size when there is one."
  [sizes size install-size region]
  (and (offered sizes size region)
       (or (nil? install-size) (offered sizes install-size region))))

(defn- not-offered?
  [sizes region slug]
  (nil? (offered sizes slug region)))

(defn- lacks-some?
  [sizes wanted region]
  (boolean (some (partial not-offered? sizes region) wanted)))

(defn- region-line
  "fra1 doesn't offer s-1vcpu-1gb or s-1vcpu-2gb now; or: ams3 offers s-1vcpu-1gb and s-1vcpu-2gb."
  [sizes wanted region]
  (let [missing (filter (partial not-offered? sizes region) wanted)]
    (if (seq missing)
      (str region " doesn't offer " (log/listed missing "or") " now")
      (str region " offers " (log/listed wanted)))))

(defn- regions-found
  "What each region tried offers, up to the first that offers every size wanted."
  [wanted tried answer]
  (let [sizes (:sizes answer)
        [lacking more] (split-with (partial lacks-some? sizes wanted) tried)]
    (->> (concat lacking (take 1 more))
         (map (partial region-line sizes wanted))
         (str/join "; "))))

(defn- size-text
  "A size for a sentence: s-1vcpu-1gb (1 GB RAM, 25 GB disk, $6/mo)."
  [{:keys [slug memory disk price-monthly]}]
  (str slug " (" (quot memory 1024) " GB RAM, " disk " GB disk, $" price-monthly "/mo)"))

(defn- region-prefix
  "The region a host's name starts with, when it does: fra1 in fra1-02."
  [host]
  (first (str/split host #"-")))

(defn choose-the-region
  [{:keys [host size install-size region fallback-regions] :as ctx}]
  (log/step "choose the region: the first that offers the sizes")
  (let [tried (distinct (cons region fallback-regions))
        wanted (remove nil? [size install-size])
        sizes (-> (log/call ocean/api (assoc (access ctx) :path "/v2/sizes?per_page=200")
                            {:trying (str "the regions in order, " (log/listed tried) ", for " (log/listed wanted))
                             :found (partial regions-found wanted tried)})
                  :sizes)
        chosen (->> tried
                    (filter (partial offers-the-sizes? sizes size install-size))
                    first)]
    (when-not chosen
      (throw (ex-info (str "no region of " (vec tried) " offers " size
                           (when install-size (str " and " install-size " (:install-size)"))
                           " now: add one to :fallback-regions, or pick other sizes")
                      {})))
    (let [final-size (offered sizes size chosen)
          grown-size (when install-size (offered sizes install-size chosen))
          named-for (region-prefix host)]
      (log/say {:so [(str "the droplet goes in " chosen
                          (when (not= region chosen) (str ", not " region " (the first choice)"))
                          ": created at " (size-text final-size)
                          (when grown-size (str ", grown to " (:slug grown-size) " for the install (the disk stays "
                                                (:disk final-size) " GB), then back")))
                     (when (and (not= chosen named-for) (some #{named-for} tried))
                       (str "note that " host " is named for " named-for " but will be in " chosen))]})
      (assoc ctx
             :region chosen
             :price {:install (:price-monthly (or grown-size final-size))
                     :final (:price-monthly final-size)}))))

(defn- key-part
  "An SSH public key without its comment, to compare: \"ssh-ed25519 AAAA...\"."
  [public-key]
  (when-let [[_ key-type key-text] (some->> public-key str/trim (re-matches public-key-pattern))]
    (str key-type " " key-text)))

(defn- named-key
  [wanted ssh-key]
  (= wanted (:name ssh-key)))

(defn- key-named
  [ssh-key ssh-keys]
  (->> ssh-keys
       (filter (partial named-key ssh-key))
       first))

(defn- key-found
  [ssh-key ssh-keys]
  (if-let [found (key-named ssh-key ssh-keys)]
    (str ssh-key ": id " (:id found) ", fingerprint " (:fingerprint found))
    (str "no key named " ssh-key ", of " (count ssh-keys) ": " (log/listed (map :name ssh-keys)))))

(defn find-the-ssh-key
  [{:keys [ssh-key identity] :as ctx}]
  (log/step "find the SSH key root will log in with")
  (let [found (->> (log/call ocean/ssh-keys (access ctx)
                             {:trying (str "look for the DigitalOcean SSH key named " ssh-key)
                              :found (partial key-found ssh-key)})
                   (key-named ssh-key))
        public-file (when identity (io/file (str identity ".pub")))]
    (when-not found
      (throw (ex-info (str "no DigitalOcean SSH key named " ssh-key ": fb digitalocean ssh-key list shows them") {})))
    (when public-file
      (when-not (.isFile public-file)
        (throw (ex-info (str "no " public-file ": the public key next to :identity, to check it is " ssh-key) {})))
      (when (not= (key-part (slurp public-file)) (key-part (:public_key found)))
        (throw (ex-info (str ":identity " identity " is not the DigitalOcean key " ssh-key) {}))))
    (log/say (if public-file
               {:trying (str "check " public-file " is that key")
                :found "it is the same key"
                :so (str "the new droplet lets root in with it, and the flow logs in with " identity)}
               {:so "the new droplet lets root in with it; the flow logs in with the key from :key-source"}))
    (assoc ctx :ssh-key-id (:id found))))

(defn- hosts-in
  [{:keys [dir hosts-file]}]
  (let [file (io/file dir hosts-file)]
    (when-not (.isFile file)
      (throw (ex-info (str "no " hosts-file " in " dir ": is :dir the nixos flake?") {})))
    (json/read-str (slurp file))))

(defn- droplets-found
  [host droplets]
  (case (count droplets)
    0 (str "no droplet named " host)
    1 (str "a droplet named " host " already: " (-> droplets first :id))
    (str (count droplets) " droplets named " host)))

(defn check-the-host-is-new
  [{:keys [host adopt host-config hosts-file] :as ctx}]
  (log/step "check the host is new")
  (let [in-flake (contains? (hosts-in ctx) host)
        droplets (log/call ocean/droplets (assoc (access ctx) :name host)
                           {:trying (str "look for a droplet named " host ", and for " host " in " hosts-file)
                            :found [(partial droplets-found host)
                                    (str host (if in-flake " is in " " is not in ") hosts-file)]})]
    (when (< 1 (count droplets))
      (throw (ex-info (str (count droplets) " droplets are named " host ": sort that out by hand first") {})))
    (when (and (seq droplets) (not adopt))
      (throw (ex-info (str "a droplet named " host " is there already (" (-> droplets first :id) "): "
                           "to go on with it, set :adopt true (--overrides '{:adopt true}')") {})))
    (when (and in-flake (#{:write :pr} host-config) (not adopt))
      (throw (ex-info (str host " is in the hosts file already: pick a new name, or set :adopt true") {})))
    (when (and (not in-flake) (= :check host-config))
      (throw (ex-info (str host " is not in the hosts file: the install part only checks it, so run the prepare part "
                           "first and merge its pull request")
                      {})))
    (log/say {:so (if (seq droplets)
                    (str "going on with droplet " (-> droplets first :id) " (:adopt is on)")
                    (str "the next stage creates " host))})
    ctx))

(defn main
  [ctx]
  (-> ctx
      check-the-config
      fill-in-the-paths
      check-the-token
      choose-the-region
      find-the-ssh-key
      check-the-host-is-new))
