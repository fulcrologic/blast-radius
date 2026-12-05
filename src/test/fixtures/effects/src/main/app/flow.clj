(ns app.flow
  (:require [datomic.api :as d]))
(defn store! [conn v] (d/transact conn [{:calc/result v}]))
(defn compute-and-store! [conn x] (store! conn (* x 2)))
(defn read-result [e] (:calc/result e))
(defn other-writer! [conn] (d/transact conn [{:calc/result 0}]))
(defn build-result [v] {:calc/result v})
