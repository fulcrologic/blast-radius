(ns shop.resolvers
  (:require [com.wsscode.pathom3.connect.operation :as pco]
            [shop.helpers :as h]))

(pco/defresolver invoice-summary [env {:invoice/keys [id]}]
  {::pco/input  [:invoice/id]
   ::pco/output [:invoice/summary]}
  {:invoice/summary (h/summarize id)})

(pco/defresolver invoice-badge [env {:invoice/keys [id]}]
  {::pco/input  [:invoice/id]
   ::pco/output [:invoice/badge]}
  {:invoice/badge (str "#" id)})
