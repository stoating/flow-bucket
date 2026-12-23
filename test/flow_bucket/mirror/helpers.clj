(ns flow-bucket.mirror.helpers
  "The mirror tests' config, and a target to mirror into."
  (:require [clojure.java.io :as io]
            [flow-bucket.helpers.repos :refer [git! link!]]
            [flow-bucket.helpers.temp :refer [temp-dir]]))

(def fixture "test/flow_bucket/mirror/fixture")

(def config
  {:target "o/skill"
   :copy [{:from (str fixture "/plugin") :to "." :exclude ["skills/evals"]}
          {:from (str fixture "/LICENSE") :to "LICENSE"}]
   :message ["Sync from {repository}@{short-sha}" "{sha}"]
   :committer {:name "bot" :email "bot@example.com"}
   :dir ".flow/target"
   :summary {:title "Mirror"}})

(defn target!
  "A bare remote with one commit (a stale file) and a clone of it to mirror into."
  []
  (let [remote (temp-dir "skill.git")
        seed (temp-dir "seed")
        clone (temp-dir "clone")]
    (git! "." "init" "-q" "--bare" "-b" "main" remote)
    (git! "." "clone" "-q" remote seed)
    (spit (io/file seed "OLD.md") "stale")
    (git! seed "add" "-A")
    (git! seed "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-qm" "seed")
    (git! seed "push" "-q" "origin" "main")
    (git! "." "clone" "-q" remote clone)
    {:remote remote :clone clone}))

(defn linked!
  "A folder in target/ holding plugin/a.md and plugin/leak (a link to a file outside), and out (a link to a folder outside)."
  []
  (let [root (str "target/link-test-" (System/nanoTime))
        outside (temp-dir "outside")]
    (spit (doto (io/file root "plugin" "a.md") io/make-parents) "a")
    (spit (io/file outside "secret") "s")
    (link! (io/file root "plugin" "leak") (io/file outside "secret"))
    (link! (io/file root "out") outside)
    root))
