(ns flow-bucket.helpers.repos
  "Real git repositories and links, for the tests."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn git!
  "Runs git in `dir`; its output, or throws."
  [dir & args]
  (let [{:keys [exit err out]} (apply shell/sh "git" (concat args [:dir dir]))]
    (when-not (zero? exit) (throw (ex-info (str "git " (str/join " " args) ": " err) {})))
    out))

(defn link!
  "Makes `link` a symbolic link to `to`."
  [link to]
  (io/make-parents (io/file link))
  (Files/createSymbolicLink (.toPath (io/file link)) (.toPath (io/file to)) (make-array FileAttribute 0)))
