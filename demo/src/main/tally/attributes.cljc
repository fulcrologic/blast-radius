(ns tally.attributes
  "RAD attribute declarations."
  (:require
   [com.fulcrologic.rad.attributes :refer [defattr]]
   [com.fulcrologic.rad.attributes-options :as ao]))

(defattr customer-tier :customer/tier :enum
  {ao/identities        #{:customer/id}
   ao/enumerated-values #{:tier/standard :tier/gold :tier/staff}})

(def attributes [customer-tier])
