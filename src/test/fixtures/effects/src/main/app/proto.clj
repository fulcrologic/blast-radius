(ns app.proto
  (:require [datomic.api :as d]))
(defprotocol Store (put! [this v]))
(defrecord DbStore [conn]
  Store
  (put! [this v] (d/transact conn [{:store/value v}])))
(extend-type String
  Store
  (put! [this v] (str this v)))
(defn use-store [s v] (put! s v))
(defn read-store [e] (:store/value e))
