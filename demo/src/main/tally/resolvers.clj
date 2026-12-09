(ns tally.resolvers
  "The API the client talks to."
  (:require
   [com.wsscode.pathom3.connect.operation :as pco]
   [tally.db :as db]
   [tally.invoice :as invoice]
   [tally.log :as log]
   [tally.money :as money]
   [tally.payment :as payment]))

(pco/defresolver invoice-totals [{:keys [db]} {:invoice/keys [id]}]
  {::pco/input  [:invoice/id]
   ::pco/output [:invoice/total :invoice/balance :invoice/display-total :invoice/overdue?]}
  (log/info! "invoice-totals" id)
  (let [invoice (invoice/fetch db id)]
    {:invoice/total         (:invoice/total invoice)
     :invoice/balance       (payment/balance db invoice)
     :invoice/display-total (money/fmt (:invoice/total invoice) "USD")
     :invoice/overdue?      (boolean (invoice/overdue? invoice (java.util.Date.)))}))

(pco/defresolver customer-card [{:keys [db]} {:customer/keys [id]}]
  {::pco/input  [:customer/id]
   ::pco/output [:customer/name :customer/tier :customer/badge]}
  (let [customer (db/pull db [:customer/name :customer/tier] [:customer/id id])]
    (assoc customer :customer/badge (name (:customer/tier customer :tier/standard)))))

(pco/defmutation pay-invoice [{:keys [conn actor]} {:payment/keys [invoice amount currency]}]
  {::pco/output [:invoice/id]}
  (payment/record! conn actor {:invoice-id invoice :amount amount :currency currency})
  {:invoice/id invoice})
