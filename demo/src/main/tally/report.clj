(ns tally.report
  "Read-only reporting."
  (:require
   [tally.invoice :as invoice]))

(defn aging-row
  [invoice now]
  {:number   (:invoice/number invoice)
   :due      (:invoice/due-date invoice)
   :overdue? (invoice/overdue? invoice now)})

(defn aging-report
  [db now]
  (for [[id _total] (invoice/open-invoices db)]
    (aging-row (invoice/fetch db id) now)))
