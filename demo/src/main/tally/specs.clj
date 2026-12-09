(ns tally.specs
  (:require
   [clojure.spec.alpha :as s]))

(s/def :invoice/total decimal?)
(s/def :invoice/status #{:status/draft :status/open :status/paid})
(s/def :payment/amount pos?)
