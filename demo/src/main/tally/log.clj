(ns tally.log
  "Logging. Called for effect everywhere; nothing depends on what it returns.")

(defn info!
  [msg & kvs]
  (println "INFO" msg kvs))

(defn debug!
  [msg & kvs]
  (println "DEBUG" msg kvs))
