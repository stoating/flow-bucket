(ns fun-bucket-pin
  "The workflows run fb (`fb github workflow-commit`) from a commit of fun-bucket, before flow-bucket is checked
   out: the one deps.edn pins. bb pin:sync writes it into them; bb pin:check (CI) fails when one differs."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]))

(def workflows
  [".github/workflows/checks.yml" ".github/workflows/mirror.yml" ".github/workflows/nixos-deploy.yml"
   ".github/workflows/nixos-provision.yml" ".github/workflows/release.yml"])

(def ^:private pin-pattern
  #"(io\.github\.stoating/fun-bucket-cli \{[^}]*:git/sha \")([0-9a-f]{40})(\")")

(defn deps-sha
  "The fun-bucket commit in the text of deps.edn."
  [deps-text]
  (get-in (edn/read-string deps-text) [:deps 'io.github.stoating/fun-bucket :git/sha]))

(defn workflow-shas
  "The fun-bucket commits a workflow's text runs fb from."
  [text]
  (mapv (fn [[_ _ sha _]] sha) (re-seq pin-pattern text)))

(defn with-sha
  "The workflow's text with every fb pin set to `sha`."
  [text sha]
  (str/replace text pin-pattern (fn [[_ before _ after]] (str before sha after))))

(defn problems
  "What is out of step, by file: no pin, or one that is not `sha`."
  [sha texts]
  (->> texts
       (keep (fn [[file text]]
               (let [shas (workflow-shas text)]
                 (cond
                   (empty? shas) (str file ": runs fb from no pinned fun-bucket commit")
                   (not= #{sha} (set shas)) (str file ": runs fb from " (str/join ", " (distinct shas))
                                                 ", deps.edn pins " sha)))))
       vec))

(defn- texts
  []
  (mapv (fn [file] [file (slurp file)]) workflows))

(defn sync!
  []
  (let [sha (deps-sha (slurp "deps.edn"))]
    (doseq [[file text] (texts)]
      (let [synced (with-sha text sha)]
        (when (not= text synced)
          (spit file synced)
          (println "wrote" file))))))

(defn check!
  []
  (let [sha (deps-sha (slurp "deps.edn"))
        found (problems sha (texts))]
    (if (seq found)
      (do (run! println found)
          (println "run bb pin:sync")
          (System/exit 1))
      (println (str "the workflows run fb from fun-bucket " sha ", as deps.edn pins")))))
