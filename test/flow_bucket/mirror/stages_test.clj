(ns flow-bucket.mirror.stages-test
  "The whole mirror flow, stage by stage, on a real target cloned from a bare remote; push last."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [flow-bucket.helpers.repos :refer [git!]]
            [flow-bucket.helpers.temp :refer [quietly temp-dir]]
            [flow-bucket.mirror.01-prepare :as prepare]
            [flow-bucket.mirror.02-copy :as copy]
            [flow-bucket.mirror.03-commit :as commit]
            [flow-bucket.mirror.04-push :as push]
            [flow-bucket.mirror.helpers :refer [config linked! target!]]
            [fun-bucket.-base.input.core :as input]))

(defn- run-quietly [f & args]
  (:value (quietly (fn [] (apply f args)))))

(deftest prepare
  (with-redefs [input/environment (fn [variable] (get {"GITHUB_REPOSITORY" "o/r" "GITHUB_SHA" "abc1234567"} variable))]
    (testing "standard: the config checked, the commit being mirrored noted"
      (is (= {:repository "o/r" :sha "abc1234567" :short-sha "abc1234"}
             (select-keys (:source (run-quietly prepare/main config)) [:repository :sha :short-sha])))))
  (testing "edge: a config that can't be used"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":target" (run-quietly prepare/main (dissoc config :target))))))

(deftest a-whole-mirror
  (with-redefs [input/environment (constantly nil)]
    (let [{:keys [remote clone]} (target!)
          ctx (assoc config :dir clone :source {:repository "o/r" :sha "abc1234567" :short-sha "abc1234"})]
      (testing "copy: the target becomes the copies; .git stays"
        (let [copied (run-quietly copy/main ctx)
              files (->> (git! clone "ls-files" "--others" "--exclude-standard") str/split-lines sort)]
          (is (= [".hidden/plugin.json" "LICENSE" "SKILL.md" "run.sh"] files))
          (is (not (.exists (io/file clone "OLD.md"))))
          (is (not (.exists (io/file clone "skills/evals"))) "excluded")
          (is (.canExecute (io/file clone "run.sh")) "file modes are kept")
          (is (= [3 1] (map :files (:copies copied))))))
      (testing "commit: everything that changed, with the filled message"
        (let [committed (run-quietly commit/main ctx)]
          (is (some #{"D\tOLD.md"} (:changed committed)))
          (is (= "Sync from o/r@abc1234\n\nabc1234567" (str/trim (git! clone "log" "-1" "--format=%B"))))
          (is (= "bot\n" (git! clone "log" "-1" "--format=%cn")))
          (testing "push: the remote has it"
            (run-quietly push/main committed)
            (is (= (:commit committed) (str/trim (git! remote "rev-parse" "main")))))))
      (testing "again, with nothing new: no commit, no push"
        (run-quietly copy/main ctx)
        (let [committed (run-quietly commit/main ctx)
              pushed (quietly (fn [] (push/main committed)))]
          (is (= {:changed [] :commit nil} (select-keys committed [:changed :commit])))
          (is (str/includes? (:out pushed) "nothing to push: the target was up to date")))))))

(deftest copy-stops
  (testing "edge: :dir not the target's own checkout: nothing is emptied"
    (let [plain (temp-dir "plain")]
      (spit (io/file plain "keep.txt") "k")
      (is (thrown? clojure.lang.ExceptionInfo (run-quietly copy/main (assoc config :dir plain))))
      (is (.exists (io/file plain "keep.txt")))))
  (testing "edge: a source holding a link: nothing is emptied"
    (let [{:keys [clone]} (target!)
          root (linked!)
          copying (fn [] (run-quietly copy/main (assoc config :dir clone :copy [{:from (str root "/plugin") :to "." :exclude []}])))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"plugin holds links" (copying)))
      (is (.exists (io/file clone "OLD.md"))))))

(deftest markers
  (is (:flow/publishes (meta #'push/main))))
