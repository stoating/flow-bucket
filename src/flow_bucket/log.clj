(ns flow-bucket.log
  "What a flow prints besides what fun-bucket's calls spill: each step's name as it starts, and notes."
  (:require [bucket :as b]
            [bucket.log :as log]
            [bucket.spouts :as spouts]))

(defn step
  "Prints the step starting: \"-- look at the repository\"."
  [step-name]
  (->> step-name
       (str "-- ")
       println))

(defn note
  "Prints `data`: what a step found or did."
  [data]
  (-> (b/grab nil)
      (log/log data)
      (spouts/spill :stdout [:logs]))
  nil)
