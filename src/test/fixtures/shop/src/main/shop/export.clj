(ns shop.export
  (:require [datomic.api :as d]))

(defn status-of
  "Pure reader of a persisted attribute."
  [inv]
  (:invoice/status inv))

(defn export-status!
  "Calls the reader and PERSISTS what it returns under another attribute."
  [conn inv]
  (d/transact conn [{:export/status (status-of inv)}]))
