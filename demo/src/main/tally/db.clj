(ns tally.db
  "The app's facade over the database library. It keeps `datomic.api`'s function names and
   argument order, so `.blast-radius.edn` maps it with `:sink-ns-aliases`."
  (:require
   [datomic.api :as d]
   [tally.log :as log]))

(defonce conn-ref (atom nil))

(defn conn
  "The live connection `tally.system/start!` installed."
  []
  @conn-ref)

(defn transact
  [conn tx]
  (log/debug! "transact" (count tx))
  @(d/transact conn tx))

(defn q
  [query db & args]
  (apply d/q query db args))

(defn pull
  [db pattern eid]
  (d/pull db pattern eid))
