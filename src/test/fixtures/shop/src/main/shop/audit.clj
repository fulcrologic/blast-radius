(ns shop.audit
  (:require [datomic.api :as d]))

(def audit-pattern
  "A pull pattern held in a var."
  [:invoice/notes {:invoice/lines [:line/qty]}])

(defn audit-log!
  "Reads an invoice through pull patterns and WRITES an audit row."
  [conn eid]
  (let [db  (d/db conn)
        inv (d/pull db [:invoice/notes {:invoice/lines [:line/sku]}] eid)
        raw (-> db (d/pull audit-pattern eid))]
    (d/transact conn [{:audit/invoice eid
                       :audit/note    (:invoice/notes inv)
                       :audit/lines   (count (:invoice/lines raw))}])))
