(ns shop.queries
  (:require [com.wsscode.pathom3.connect.operation :as pco]
            [shop.pathom :refer [defquery]]))

(defquery invoice-age [env {:invoice/keys [id]}]
  {::pco/input  [:invoice/id]
   ::pco/output [:invoice/age]}
  {:invoice/age 3})
