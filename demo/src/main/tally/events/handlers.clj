(ns tally.events.handlers
  "What happens when something happens. Each form registers a handler when the namespace loads."
  (:require
   [tally.db :as db]
   [tally.events :as events]
   [tally.notify :as notify]))

(events/on! :invoice/paid
            (fn [{:keys [conn invoice-id]}]
              (db/transact conn [{:invoice/id      invoice-id
                                  :invoice/status  :status/paid
                                  :invoice/paid-at (java.util.Date.)}])))

(events/on! :invoice/paid
            (fn [{:keys [invoice-id]}]
              (notify/send! notify/default-notifier
                            {:notice/kind :notice/paid :notice/invoice invoice-id})))
