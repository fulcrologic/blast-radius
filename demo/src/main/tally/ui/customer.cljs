(ns tally.ui.customer
  (:require
   [com.fulcrologic.fulcro.components :as comp :refer [defsc]]
   [com.fulcrologic.fulcro.dom :as dom]))

(defsc CustomerCard [this {:customer/keys [name badge]}]
  {:query [:customer/id :customer/name :customer/badge]
   :ident :customer/id}
  (dom/div name (dom/small badge)))
