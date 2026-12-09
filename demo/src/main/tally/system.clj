(ns tally.system
  (:require
   [datomic.api :as d]
   [tally.db :as db]
   [tally.rates :as rates]))

(defn start!
  [uri]
  (reset! db/conn-ref (d/connect uri))
  (rates/refresh!))
