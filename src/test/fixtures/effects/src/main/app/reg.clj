(ns app.reg
  (:require [datomic.api :as d]))
(defonce handlers (atom {}))
(defn reg! [k f] (swap! handlers assoc k f))
(defn dispatch! [k arg] ((get @handlers k) arg))
(reg! :evt/paid (fn [conn] (d/transact conn [{:evt/paid-at 1}])))
(defn read-paid [e] (:evt/paid-at e))
(defn fire! [conn] (dispatch! :evt/paid conn))
