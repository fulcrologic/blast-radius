(ns tally.ui.invoice
  (:require
   [com.fulcrologic.fulcro.components :as comp :refer [defsc]]
   [com.fulcrologic.fulcro.dom :as dom]))

(defsc InvoiceTotals [this {:invoice/keys [total display-total balance]}]
  {:query [:invoice/id :invoice/total :invoice/display-total :invoice/balance]
   :ident :invoice/id}
  (dom/div (dom/span display-total) (dom/span (str balance " of " total))))

(defsc InvoiceStatus [this {:invoice/keys [status overdue? paid-at]}]
  {:query [:invoice/id :invoice/status :invoice/overdue? :invoice/paid-at]
   :ident :invoice/id}
  (dom/div (name status) (when overdue? " (overdue)") (str paid-at)))

(defn pay!
  "Sends a payment to the server."
  [this invoice-id amount]
  (comp/transact! this [(list 'tally.resolvers/pay-invoice
                              {:payment/invoice  invoice-id
                               :payment/amount   amount
                               :payment/currency "USD"})]))
