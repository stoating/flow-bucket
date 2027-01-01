(ns flow-bucket.nixos-provision.helpers
  "The nixos-provision flow's test helpers: an in-memory DigitalOcean (fun-bucket's test fake, cut down: droplets
   that boot and actions that finish on the second look, sizes, SSH keys, records), a nixos flake's folder to
   write the host into, and the context start would build."
  (:require [bucket.log.secret :as secret]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.-core.context :as context]
            [flow-bucket.helpers.repos :refer [git!]]
            [flow-bucket.helpers.temp :refer [temp-dir]]
            [fun-bucket.-base.http.core :as http]
            [fun-bucket.-base.input.core :as input]
            [fun-bucket.-base.wait.core :as wait]))

(def api-url "https://do.example.test")

(def token "do-test-token")

(def public-key
  "The SSH key root logs in with, as DigitalOcean keeps it."
  "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIPVbAM8bLgrBm5w8brOfhyD0YzsKwfaFg3grmBODXSFK me@here")

(defn account
  "A fresh account: no droplets, the sizes (s-1vcpu-1gb and s-1vcpu-2gb in fra1 and ams3, s-2vcpu-4gb only in
   ams3), one SSH key, and stoating.com with no records."
  []
  {:droplets (sorted-map)
   :actions {}
   :sizes [{:slug "s-1vcpu-2gb" :available true :regions ["ams3" "fra1"] :price_monthly 12.0 :memory 2048 :disk 50}
           {:slug "s-1vcpu-1gb" :available true :regions ["ams3" "fra1"] :price_monthly 6.0 :memory 1024 :disk 25}
           {:slug "s-2vcpu-4gb" :available true :regions ["ams3"] :price_monthly 24.0 :memory 4096 :disk 80}]
   :ssh-keys [{:id 500 :name "framework-protected" :fingerprint "aa:bb" :public_key public-key}]
   :records {"stoating.com" []}
   :next-id 1000
   :requests []})

(defn- respond
  [status body]
  {:status status :body (if (nil? body) "" (json/write-str body))})

(def ^:private not-found
  (respond 404 {:id "not_found" :message "The resource you requested could not be found."}))

(defn- next-id
  [state]
  [(update state :next-id inc) (:next-id state)])

(defn- booted
  [droplet]
  (assoc droplet
         :status "active"
         :networks {:v4 [{:ip_address "10.110.0.2" :netmask "255.255.240.0" :gateway "10.110.0.1" :type "private"}
                         {:ip_address "203.0.113.7" :netmask "255.255.240.0" :gateway "203.0.112.1" :type "public"}]}))

(defn- look-at-droplet
  [state id]
  (if-let [droplet (get-in state [:droplets id])]
    (let [seen (cond-> droplet (and (= "new" (:status droplet)) (:looked droplet)) booted)]
      [(assoc-in state [:droplets id] (assoc seen :looked true)) (respond 200 {:droplet (dissoc seen :looked)})])
    [state not-found]))

(defn- finish-action
  [state {:keys [type resource_id size] :as action}]
  (let [state (assoc-in state [:actions (:id action)] (assoc action :status "completed"))]
    (case type
      ("power_off" "shutdown") (assoc-in state [:droplets resource_id :status] "off")
      "power_on" (assoc-in state [:droplets resource_id :status] "active")
      "resize" (assoc-in state [:droplets resource_id :size_slug] size)
      state)))

(defn- look-at-action
  [state id]
  (if-let [action (get-in state [:actions id])]
    (if (and (= "in-progress" (:status action)) (:looked action))
      (let [state (finish-action state (dissoc action :looked))]
        [state (respond 200 {:action (get-in state [:actions id])})])
      [(assoc-in state [:actions id :looked] true) (respond 200 {:action (dissoc action :looked)})])
    [state not-found]))

(defn- new-action
  [state droplet-id type extra]
  (let [[state id] (next-id state)
        action (merge {:id id :status "in-progress" :type type :resource_id droplet-id} extra)]
    [(assoc-in state [:actions id] action) action]))

(defn- create-droplet
  [state body]
  (let [[state id] (next-id state)
        droplet {:id id :name (:name body) :status "new" :size_slug (:size body)
                 :region {:slug (:region body)} :image {:slug (:image body)}
                 :tags (vec (:tags body)) :ssh_keys (vec (:ssh_keys body)) :networks {:v4 []}}]
    [(assoc-in state [:droplets id] droplet) (respond 202 {:droplet droplet})]))

(defn- named
  [wanted x]
  (= wanted (:name x)))

(defn- unlooked
  [droplet]
  (dissoc droplet :looked))

(defn- page-of
  [key items]
  (respond 200 {key (vec items) :meta {:total (count items)}}))

(defn- handle
  [state method path query body]
  (let [[_ _ b c d] (str/split path #"/")]
    (cond
      (= [:get "/v2/account"] [method path])
      [state (respond 200 {:account {:status "active" :droplet_limit 10}})]

      (= [:get "/v2/account/keys"] [method path])
      [state (page-of :ssh_keys (:ssh-keys state))]

      (= [:get "/v2/sizes"] [method path])
      [state (page-of :sizes (:sizes state))]

      (= [:get "/v2/droplets"] [method path])
      [state (page-of :droplets (cond->> (map unlooked (vals (:droplets state)))
                                  (get query "name") (filter (partial named (get query "name")))))]

      (= [:post "/v2/droplets"] [method path])
      (create-droplet state body)

      (and (= "droplets" b) c (nil? d) (= :get method))
      (look-at-droplet state (parse-long c))

      (and (= "droplets" b) (= "actions" d) (= :post method))
      (let [[state action] (new-action state (parse-long c) (:type body) (select-keys body [:size :disk]))]
        [state (respond 201 {:action action})])

      (and (= "actions" b) c (= :get method))
      (look-at-action state (parse-long c))

      (and (= "domains" b) (= "records" d) (= :get method))
      [state (page-of :domain_records (get-in state [:records c]))]

      (and (= "domains" b) (= "records" d) (= :post method))
      (let [[state id] (next-id state)
            record (assoc (select-keys body [:type :name :data :ttl]) :id id)]
        [(update-in state [:records c] conj record) (respond 201 {:domain_record record})])

      :else [state not-found])))

(defn- fake-send
  [cloud request]
  (let [path (str/replace (subs (:uri request) (count api-url)) #"\?.*$" "")
        body (some-> (:body request) (json/read-str :key-fn keyword))
        response (atom nil)]
    (swap! cloud (fn [state]
                   (let [[new-state answer] (if (= token (secret/reveal (:token request)))
                                              (handle state (:method request) path (:query-params request) body)
                                              [state (respond 401 {:id "unauthorized" :message "no"})])]
                     (reset! response answer)
                     (update new-state :requests conj {:method (:method request) :path path :body body}))))
    @response))

(defn with-digitalocean
  "Runs (thunk) against `cloud` (an atom of `account`), the token and address in the environment, waits not
   paused, and no GitHub."
  [cloud thunk]
  (with-redefs [http/send-request (partial fake-send cloud)
                wait/pause! (constantly nil)
                input/environment (fn [name] (get {"DIGITALOCEAN_API_URL" api-url
                                                   "DIGITALOCEAN_TOKEN" token}
                                                  name))]
    (thunk)))

(def hosts-json
  "The flake's hosts file, as ~/nixos keeps it."
  (str "{\n"
       "  \"fra1-01\": {\n"
       "    \"domain\": \"stoating.com\",\n"
       "    \"address\": \"164.92.237.226\",\n"
       "    \"prefixLength\": 20,\n"
       "    \"gateway\": \"164.92.224.1\"\n"
       "  }\n"
       "}\n"))

(defn flake!
  "A git repository standing in for the nixos flake: its hosts file, committed. Its folder."
  []
  (let [dir (temp-dir "nixos")
        file (io/file dir "modules/hosts/digital-ocean/hosts.json")]
    (io/make-parents file)
    (spit file hosts-json)
    (git! dir "init" "-q" "-b" "main")
    (git! dir "add" ".")
    (git! dir "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "hosts")
    dir))

(defn flake-with-remote!
  "As flake!, cloned from a bare remote it was pushed to (main): {:dir :remote}."
  []
  (let [origin (flake!)
        remote (temp-dir "nixos.git")
        dir (temp-dir "nixos-clone")]
    (git! "." "init" "-q" "--bare" "-b" "main" remote)
    (git! origin "push" "-q" remote "main")
    (git! "." "clone" "-q" remote dir)
    {:dir dir :remote remote}))

(defn- program-in
  [program dir]
  (io/file dir program))

(defn- runnable?
  [^java.io.File file]
  (.canExecute file))

(defn on-path?
  "Whether `program` is on PATH: the devenv shell has ssh-keygen and ssh-to-age, a bare CI runner may not."
  [program]
  (->> (str/split (or (System/getenv "PATH") "") #":")
       (map (partial program-in program))
       (some runnable?)
       boolean))

(defn identity-file!
  "A private key file whose .pub is the DigitalOcean key (the private part is never read)."
  []
  (let [dir (temp-dir "keys")
        path (str (io/file dir "id_ed25519_protected"))]
    (spit path "not a key")
    (spit (str path ".pub") (str public-key "\n"))
    path))

(defn context
  "The context start builds for fra1-02 in the flake at `dir`."
  [dir & {:as config}]
  (-> (context/defaults "nixos-provision")
      (merge {:host "fra1-02" :ssh-key "framework-protected" :identity (identity-file!) :dir dir
              :domain "stoating.com" :region "fra1" :fallback-regions ["ams3"]
              :hosts-file "modules/hosts/digital-ocean/hosts.json" :secrets-file "secrets/{host}.yaml"}
             config)
      (assoc :flow {:name "nixos-provision" :stages []})))
