(ns flow-bucket.release.01-prepare
  "Stage 1 of the release flow: take the version, check the config, fill the version in, check the repository can
   be released from, and take the checks to run."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [flow-bucket.log :as log]
            [fun-bucket.-base.path.core :as path]
            [fun-bucket.checks.core :as checks]
            [fun-bucket.files.core :as files]
            [fun-bucket.git.core :as git]
            [fun-bucket.version.core :as version]))

(def ^:private library-pattern
  "A library's group/artifact, as Clojars and cljdoc know it: io.github.stoating/bucket."
  #"[\w.-]+/[\w.-]+")

(defn check-the-version
  [{:keys [version] :as ctx}]
  (log/step "check the version")
  (-> (version/check :version version)
      log/spill)
  ctx)

(defn- version-file-problem
  [{:keys [path before after] :as entry}]
  (cond
    (not (path/relative-path? path))
    (str "a version file needs :path, a path in this repository: " (pr-str entry))

    (not (and (string? before) (-> before str/blank? not) (string? after)))
    (str "version file " path ": :before (not blank) and :after must be the text around the version")))

(defn- config-problems
  [{:keys [version-files notes tag title assets cljdoc library branch dir message committer]}]
  (concat
   (if (and (vector? version-files) (seq version-files))
     (keep version-file-problem version-files)
     ["the context needs :version-files, a vector of {:path :before :after}"])
   (when-not (path/relative-path? notes)
     [":notes must be a path in this repository, such as \"release-notes/{version}.md\""])
   (when-not (and (string? tag) (str/includes? tag "{version}"))
     [":tag must be a string holding {version}, such as \"v{version}\""])
   (when-not (string? title)
     [":title must be the GitHub release's title, such as \"v{version}\""])
   (when-not (and (vector? assets) (every? path/relative-path? assets))
     [":assets must be a vector of paths in this repository, such as [\"target/lib-{version}.jar\"]"])
   (when-not (or (nil? cljdoc) (and (string? cljdoc) (re-matches library-pattern cljdoc)))
     [":cljdoc must be nil, or the library's \"group/artifact\" for cljdoc to build"])
   (when-not (or (nil? library) (and (string? library) (re-matches library-pattern library)))
     [":library must be nil, or the library's \"group/artifact\" on Clojars"])
   (when-not (and (string? branch) (-> branch str/blank? not))
     [":branch must name the branch a release is made from"])
   (when-not (and (string? dir) (-> dir str/blank? not))
     [":dir must be the repository's folder (\".\" for here)"])
   (when-not (or (string? message) (and (vector? message) (seq message) (every? string? message)))
     [":message must be a string, or a vector of paragraphs"])
   (when-not (and (-> committer :name string?) (-> committer :email string?))
     ["the context needs :committer {:name :email}"])))

(defn check-the-config
  [ctx]
  (log/step "check the release config")
  (when-let [problems (seq (config-problems ctx))]
    (-> (str/join "\n" problems)
        (ex-info {})
        throw))
  ctx)

(defn- with-version
  [version text]
  (str/replace text "{version}" version))

(defn fill-in-the-version
  [{:keys [version tag title notes assets] :as ctx}]
  (log/step "fill the version into the tag, title, notes and assets")
  (let [filled {:tag (with-version version tag)
                :title (with-version version title)
                :notes (with-version version notes)
                :assets (mapv (partial with-version version) assets)}]
    (log/note filled)
    (merge ctx filled)))

(defn look-at-the-repository
  [{:keys [dir branch tag notes version-files library version] :as ctx}]
  (log/step "look at the repository")
  ;; the notes and version files there, and not links: a release would publish what a link points to
  (let [paths (->> version-files
                   (map :path)
                   distinct
                   (into [notes]))]
    (-> (files/check-paths :root dir :paths paths :exist true)
        log/spill))
  (let [found {:branch (-> (git/branch :dir dir)
                           log/spill)
               :changes (-> (git/status :untracked-files "no" :dir dir)
                            log/spill)
               :tag-here (-> (git/tag-exists :name tag :dir dir)
                             log/spill)
               :tag-on-origin (-> (git/tag-exists :name tag :remote "origin" :dir dir)
                                  log/spill)
               ;; on Clojars already: the deploy is skipped (Clojars never takes a version twice)
               :published (when library
                            (-> (version/published :library library :version version)
                                log/spill))}
        problems (cond-> []
                   (not= branch (:branch found))
                   (conj (str "a release is made from " branch ", this is " (:branch found)))

                   (seq (:changes found))
                   (conj (str "the working tree has changes: commit or drop them first ("
                              (->> (:changes found) (map str/trim) (str/join ", "))
                              ")"))

                   (:tag-here found)
                   (conj (str "the tag " tag " already exists here"))

                   (:tag-on-origin found)
                   (conj (str "the tag " tag " already exists on origin"))

                   (-> (io/file dir notes) slurp str/blank?)
                   (conj (str "the release notes at " notes " are empty: write them first")))]
    (log/note found)
    (when (seq problems)
      (-> (str/join "\n" problems)
          (ex-info {})
          throw))
    (assoc ctx :found found)))

(defn take-the-checks
  [{:keys [checks checks-from dir] :as ctx}]
  (log/step "take the checks to run")
  (let [chosen (-> (if (seq checks)
                     (checks/check :checks checks)
                     (checks/check :file (str (io/file dir checks-from))))
                   log/spill)]
    (assoc ctx :checks chosen)))

(defn main
  [ctx version]
  (-> ctx
      (assoc :version version)
      check-the-version
      check-the-config
      fill-in-the-version
      look-at-the-repository
      take-the-checks))
