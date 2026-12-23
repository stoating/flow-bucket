(ns flow-bucket.log
  "What a flow prints: each step's name as it starts, what fun-bucket's calls logged, and notes."
  (:require [bucket :as b]
            [bucket.log :as log]
            [bucket.spouts :as spouts]))

(defn step
  "Prints the step starting: \"-- look at the repository\"."
  [step-name]
  (->> step-name
       (str "-- ")
       println))

(defn spill
  "Prints what a fun-bucket call logged and its errors, and gives its value; throws when it failed."
  [bucket]
  (spouts/spill bucket :stdout [:logs :errors] :throw-fn (spouts/throw-when :error)))

(defn note
  "Prints `data`: what a step found or did."
  [data]
  (-> (b/grab nil)
      (log/log data)
      (spouts/spill :stdout [:logs]))
  nil)
