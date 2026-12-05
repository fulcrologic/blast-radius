(ns shop.ui
  (:require [com.fulcrologic.fulcro.components :as comp :refer [defsc]]))

(defsc InvoiceCard [this props]
  {:query [:invoice/id :invoice/summary]
   :ident :invoice/id}
  nil)

(defsc BadgeChip [this props]
  {:query [:invoice/id :invoice/badge]
   :ident :invoice/id}
  nil)

(defn send-discount!
  "Sends mutation params to the server."
  [this id amount]
  (comp/transact! this [(list 'shop.server/apply-discount
                              {:discount/invoice id :discount/amount amount})]))

(defsc AgeChip [this props]
  {:query [:invoice/id :invoice/age]
   :ident :invoice/id}
  nil)
