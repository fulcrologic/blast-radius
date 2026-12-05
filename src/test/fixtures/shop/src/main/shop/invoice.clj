(ns shop.invoice
  (:require [datomic.api :as d]))

(defn calc-total
  "Pure helper: sums the line amounts."
  [items]
  (reduce + 0 (map :item/amount items)))

(defn invoice-tx
  "Pure tx-data builder (returns the map the writer persists)."
  [inv]
  {:invoice/id     (:invoice/id inv)
   :invoice/status :open})

(defn save!
  "The writer: transacts the invoice (WRITE sink only, no read sink)."
  [conn inv]
  (d/transact conn [(assoc (invoice-tx inv)
                           :invoice/total (calc-total (:invoice/items inv)))]))
