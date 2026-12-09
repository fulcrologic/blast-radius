(ns tally.invoice
  "Invoices: creation, totals, due dates and the queries over them."
  (:require
   [tally.db :as db]
   [tally.money :as money]
   [tally.pricing :as pricing]
   [tally.tenant :as tenant]))

(def summary-pattern
  [:invoice/id :invoice/number :invoice/status :invoice/total :invoice/due-date
   {:invoice/customer [:customer/id :customer/name :customer/tier :customer/staff-rate]}
   {:invoice/lines [:line/sku :line/qty :line/unit-price]}])

(defn fetch
  [db id]
  (db/pull db summary-pattern [:invoice/id id]))

(defn- line->tx
  [{:keys [sku qty unit-price]}]
  {:line/sku sku :line/qty qty :line/unit-price unit-price})

(defn create!
  [conn {:keys [number customer-id lines]}]
  (db/transact conn [(tenant/scoped
                      {:invoice/id       (random-uuid)
                       :invoice/number   number
                       :invoice/status   :status/draft
                       :invoice/customer [:customer/id customer-id]
                       :invoice/lines    (mapv line->tx lines)})]))

(defn subtotal
  [invoice]
  (reduce + 0M (map money/line-total (:invoice/lines invoice))))

(defn compute-totals
  "Pure: the totals of `invoice` as tx data. Persisted by `recalculate!`."
  [invoice]
  (let [sub (subtotal invoice)
        net (pricing/discounted (:invoice/customer invoice) sub)
        tax (money/tax-for net 0.20M)]
    {:invoice/subtotal sub
     :invoice/tax      tax
     :invoice/total    (money/round2 (+ net tax))}))

(defn- store-totals!
  [conn id totals]
  (db/transact conn [(assoc totals :invoice/id id)]))

(defn recalculate!
  [conn db id]
  (store-totals! conn id (compute-totals (fetch db id))))

(defn- store-due!
  [conn id date]
  (db/transact conn [{:invoice/id id :invoice/due-date date}]))

(defn set-due-in!
  "Sets the due date `days` from now. Constructs no keyword itself."
  [conn id days]
  (store-due! conn id (java.util.Date. (+ (System/currentTimeMillis) (* days 86400000)))))

(defn open-invoices
  [db]
  (db/q '[:find ?id ?total
          :where [?e :invoice/status :status/open] [?e :invoice/id ?id] [?e :invoice/total ?total]]
        db))

(defn overdue?
  [invoice now]
  (and (= :status/open (:invoice/status invoice))
       (some-> (:invoice/due-date invoice) (.before now))))
