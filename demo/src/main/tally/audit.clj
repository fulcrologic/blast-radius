(ns tally.audit
  "Audited writes. A project wrapper around the facade that is NOT registered as a sink: it
   stores whatever tx it is given, plus an audit entry."
  (:require
   [tally.db :as db]))

(defn record!
  [conn actor tx]
  (db/transact conn (conj (vec tx) {:audit/actor actor :audit/at (java.util.Date.)})))

(defn recent
  [db]
  (db/q '[:find ?actor ?at
          :where [?a :audit/actor ?actor] [?a :audit/at ?at]]
        db))
