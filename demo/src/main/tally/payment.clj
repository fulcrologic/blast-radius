(ns tally.payment
  "Payments against invoices."
  (:require
   [tally.audit :as audit]
   [tally.db :as db]
   [tally.events :as events]
   [tally.model :as model]
   [tally.money :as money]))

(defn receipt-number
  [n]
  (str "R-" n))

(defn record!
  "Stores a payment (through the audited wrapper) and announces it."
  [conn actor {:keys [invoice-id amount currency]}]
  (audit/record! conn actor
                 [{:payment/id      (random-uuid)
                   :payment/invoice [:invoice/id invoice-id]
                   :payment/amount  (money/convert amount currency)
                   ::receipt-no     (receipt-number (System/currentTimeMillis))
                   ::model/source   :source/manual}])
  (events/emit! :invoice/paid {:conn conn :invoice-id invoice-id}))

(defn receipt
  [payment]
  (str (::receipt-no payment) " via " (name (::model/source payment))))

(defn paid-total
  [db invoice-id]
  (reduce + 0M (map first
                    (db/q '[:find ?amount
                            :in $ ?id
                            :where [?i :invoice/id ?id] [?p :payment/invoice ?i] [?p :payment/amount ?amount]]
                          db invoice-id))))

(defn balance
  [db invoice]
  (- (:invoice/total invoice) (paid-total db (:invoice/id invoice))))
