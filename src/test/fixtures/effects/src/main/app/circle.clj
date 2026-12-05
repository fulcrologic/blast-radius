(ns app.circle
  (:require [app.shapes :as shapes] [datomic.api :as d]))
(defmethod shapes/area :shape/circle [s]
  (* 3 (:shape/r s) (:shape/r s)))
(defmethod shapes/area :shape/stored [s]
  (d/transact (:conn s) [{:shape/cached-area (:shape/r s)}]))
