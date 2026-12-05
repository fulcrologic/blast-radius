(ns app.auto
  (:require [datomic.api :as d] [app.model :as-alias model]))
(defn save-auto! [conn v] (d/transact conn [{::total v ::model/amount v}]))
(defn save-nsmap! [conn v] (d/transact conn [#:order{:total v}]))
(defn read-auto [e] [(::total e) (::model/amount e) (:order/total e)])
