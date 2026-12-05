(ns shop.analytics
  (:require [datomic.api :as d]))

(defn add-analytics!
  "Derivation: reads the persisted total and caches a derived attribute."
  [conn eid]
  (let [inv (d/pull (d/db conn) '[*] eid)]
    (d/transact conn [{:db/id eid
                       :doc.analytics/total (* 2 (:invoice/total inv))}])))
