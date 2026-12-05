(ns shop.accounting
  (:require [datomic.api :as d]))

(defn ledger-lines
  "Reads the DERIVED attribute only."
  [db eid]
  (let [doc (d/pull db '[*] eid)]
    [(:doc.analytics/total doc)]))
