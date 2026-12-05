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
