(ns app.draw
  (:require [app.shapes :as shapes] [datomic.api :as d]))
(defn total-area [ss] (reduce + (map shapes/area ss)))
(defn save-radius! [conn r] (d/transact conn [{:shape/r r}]))
(defn show-cached [e] (str (:shape/cached-area e)))
