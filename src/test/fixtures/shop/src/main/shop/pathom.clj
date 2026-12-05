(ns shop.pathom
  "The project's own wrapper around the stock resolver macro."
  (:require [com.wsscode.pathom3.connect.operation :as pco]))

(defmacro defquery [& args] `(pco/defresolver ~@args))
