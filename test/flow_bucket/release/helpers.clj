(ns flow-bucket.release.helpers
  "The release tests' context, and a library to release: a clone of a bare remote."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.helpers.repos :refer [git!]]
            [flow-bucket.helpers.temp :refer [temp-dir]]))

(def version-files
  [{:path "build.clj" :before "(def version \"" :after "\")"}
   {:path "README.md" :before "{:mvn/version \"" :after "\"}"}])

(defn repo!
  "A clone of a bare remote, on main, holding a library at 0.1.0 with notes for 0.2.0 and a checks config."
  []
  (let [remote (temp-dir "lib.git")
        dir (temp-dir "lib")]
    (git! "." "init" "-q" "--bare" "-b" "main" remote)
    (git! "." "clone" "-q" remote dir)
    (git! dir "checkout" "-q" "-b" "main")
    (spit (io/file dir "build.clj") "(def lib 'x/lib)\n(def version \"0.1.0\")\n")
    (spit (io/file dir "README.md") "{:deps {x/lib {:mvn/version \"0.1.0\"}}}\nand {:mvn/version \"0.1.0\"}\n")
    (io/make-parents (io/file dir "release-notes" "0.2.0.md"))
    (spit (io/file dir "release-notes" "0.2.0.md") "Breaking: renamed things.\n")
    (io/make-parents (io/file dir ".github" "flow" "checks.edn"))
    (spit (io/file dir ".github" "flow" "checks.edn") "{:checks [{:id :ok :name \"OK\" :run [\"true\"]}]}")
    (git! dir "add" "-A")
    (git! dir "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-qm" "start")
    (git! dir "push" "-q" "origin" "main")
    {:remote remote :dir dir}))

(defn context
  [dir]
  {:version-files version-files
   :notes "release-notes/{version}.md"
   :tag "v{version}"
   :title "lib {version}"
   :assets ["target/lib-{version}.jar"]
   :cljdoc "x/lib"
   :branch "main"
   :dir dir
   :checks []
   :checks-from ".github/flow/checks.edn"
   :message "Release {version}"
   :committer {:name "bot" :email "bot@example.com"}
   :summary {:title "Release"}})

(defn filled
  "The context for releasing `version` from `dir`, as release/01-prepare fills it in."
  [dir version]
  (-> (context dir)
      (assoc :version version)
      (update :tag (fn [tag] (str/replace tag "{version}" version)))
      (update :notes (fn [notes] (str/replace notes "{version}" version)))))
