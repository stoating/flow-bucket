(ns flow-bucket.helpers.temp
  "Temporary files and folders for the tests."
  (:require [clojure.java.io :as io]))

(defn temp-path
  "A path for `file-name` in a new temporary folder (made; the file is not)."
  [file-name]
  (let [path (str (System/getProperty "java.io.tmpdir") "/flow-bucket-test-" (random-uuid) "/" file-name)]
    (io/make-parents path)
    path))

(defn temp-dir
  "A new, empty temporary folder named `dir-name`."
  [dir-name]
  (.getParent (io/file (temp-path (str dir-name "/x")))))

(defn quietly
  "Calls `f` with what it prints kept from the test's output: {:out what it printed, :value what it returned}."
  [f]
  (let [out (java.io.StringWriter.)
        value (binding [*out* out] (f))]
    {:out (str out) :value value}))
