(ns flow-bucket.release.stages-test
  "The release flow, stage by stage, on a library cloned from a bare remote: each stage's main on the context the
   one before left."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.helpers.repos :refer [git! link!]]
            [flow-bucket.helpers.temp :refer [quietly temp-dir]]
            [flow-bucket.release.01-prepare :as prepare]
            [flow-bucket.release.02-bump :as bump]
            [flow-bucket.release.03-run-checks :as run-checks]
            [flow-bucket.release.04-report-checks :as report-checks]
            [flow-bucket.release.05-commit :as commit]
            [flow-bucket.release.06-push :as push]
            [flow-bucket.release.helpers :refer [context repo!]]
            [bucket :as b]
            [fun-bucket.-base.input.core :as input]
            [fun-bucket.version.core :as version]))

(defn- run-quietly [f & args]
  (:value (quietly (fn [] (apply f args)))))

(defn- off-github [f]
  (with-redefs [input/environment (constantly nil)]
    (f)))

(deftest a-whole-release
  (off-github
   (fn []
     (let [{:keys [dir remote]} (repo!)
           prepared (run-quietly prepare/main (context dir) "0.2.0")]
       (testing "prepare: the version taken, filled in, the repository found ready, the checks taken from :checks-from"
         (is (= {:version "0.2.0" :tag "v0.2.0" :notes "release-notes/0.2.0.md" :assets ["target/lib-0.2.0.jar"]
                 :found {:branch "main" :changes [] :tag-here false :tag-on-origin false :published nil}}
                (select-keys prepared [:version :tag :notes :assets :found])))
         (is (= [:ok] (mapv :id (:checks prepared)))))
       (let [bumped (run-quietly bump/main prepared)]
         (testing "bump: each version file set, those that changed noted"
           (is (= ["build.clj" "README.md"] (:bumped bumped)))
           (is (str/includes? (slurp (io/file dir "build.clj")) "\"0.2.0\"")))
         (let [checked (run-quietly run-checks/main bumped)
               reported (run-quietly report-checks/main checked)]
           (testing "the checks run and pass"
             (is (= :passed (get-in checked [:results :ok :status])))
             (is (str/includes? (:table reported) "| OK | passed |")))
           (let [committed (run-quietly commit/main reported)]
             (testing "commit: the files committed, the commit tagged, nothing pushed"
               (is (= "Release 0.2.0" (str/trim (git! dir "log" "-1" "--format=%s"))))
               (is (= "bot" (str/trim (git! dir "log" "-1" "--format=%cn"))))
               (is (= (str/trim (git! dir "rev-parse" "HEAD")) (:commit committed)))
               (is (= "v0.2.0" (str/trim (git! dir "describe" "--tags" "--exact-match"))))
               (is (str/blank? (git! remote "tag" "--list"))))
             (testing "push: the branch and the tag reach origin"
               (let [_pushed (run-quietly push/main committed)]
                 (is (= "v0.2.0" (str/trim (git! remote "tag" "--list"))))
                 (is (= (str/trim (git! dir "rev-parse" "HEAD")) (str/trim (git! remote "rev-parse" "main")))))))))))))

(deftest prepare-asks-clojars
  (off-github
   (fn []
     (let [{:keys [dir]} (repo!)
           asked (atom [])]
       (with-redefs [version/published (fn [& args]
                                         (swap! asked conj (if (map? (first args)) (first args) (apply hash-map args)))
                                         (b/grab true))]
         (testing "with :library: whether the version is on Clojars already, in :found"
           (is (true? (-> (run-quietly prepare/main (assoc (context dir) :library "x/lib") "0.2.0")
                          :found :published)))
           (is (= [{:library "x/lib" :version "0.2.0"}] @asked)))
         (testing "without: not asked"
           (is (nil? (-> (run-quietly prepare/main (context dir) "0.2.0") :found :published)))
           (is (= 1 (count @asked)))))
       (testing "edge: a :library that is not group/artifact stops it"
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #":library must be"
                               (run-quietly prepare/main (assoc (context dir) :library "lib") "0.2.0"))))))))

(deftest prepare-stops
  (off-github
   (fn []
     (testing "edge: not a version"
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a version: \"next\""
                             (run-quietly prepare/main (context ".") "next"))))
     (testing "edge: no notes for the version: stopped at the files check"
       (let [{:keys [dir]} (repo!)]
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"there is no release-notes/0.3.0.md in"
                               (run-quietly prepare/main (context dir) "0.3.0")))))
     (testing "edge: the tag already on origin"
       (let [{:keys [dir]} (repo!)]
         (git! dir "tag" "v0.2.0")
         (git! dir "push" "-q" "origin" "v0.2.0")
         (git! dir "tag" "-d" "v0.2.0")
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^the tag v0.2.0 already exists on origin$"
                               (run-quietly prepare/main (context dir) "0.2.0")))))
     (testing "edge: notes that are a link (the release would publish what it points to)"
       (let [{:keys [dir]} (repo!)
             outside (temp-dir "outside")]
         (spit (io/file outside "notes.md") "from outside")
         (io/delete-file (io/file dir "release-notes" "0.2.0.md"))
         (link! (io/file dir "release-notes" "0.2.0.md") (io/file outside "notes.md"))
         (git! dir "add" "-A")
         (git! dir "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-qm" "link")
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"release-notes/0.2.0.md is a link"
                               (run-quietly prepare/main (context dir) "0.2.0"))))))))

(deftest bump-stops
  (testing "edge: a version file without a version where it says changes nothing"
    (let [{:keys [dir]} (repo!)
          ctx (-> (context dir)
                  (assoc :version "0.2.0")
                  (update :version-files conj {:path "README.md" :before "[x/lib \"" :after "\"]"}))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"README.md: no version between" (run-quietly bump/main ctx)))
      (is (str/includes? (slurp (io/file dir "build.clj")) "\"0.1.0\"")))))

(deftest commit-with-nothing-bumped
  (testing "edge: files already at the version: no commit, this one tagged"
    (let [{:keys [dir]} (repo!)
          head (str/trim (git! dir "rev-parse" "HEAD"))
          committed (run-quietly commit/main (assoc (context dir) :version "0.1.0" :tag "v0.1.0" :bumped []))]
      (is (= head (:commit committed)))
      (is (= "v0.1.0" (str/trim (git! dir "describe" "--tags" "--exact-match")))))))

(deftest markers
  (is (:flow/always (meta #'report-checks/main)))
  (is (:flow/publishes (meta #'push/main))))
