(ns shop.db
  "The project's own facade over the database library (same fn names)."
  (:require [datomic.api :as d]))

(defn transact [conn tx] (d/transact conn tx))
