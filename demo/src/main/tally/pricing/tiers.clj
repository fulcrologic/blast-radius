(ns tally.pricing.tiers
  "The discount rule of each customer tier."
  (:require
   [tally.pricing :as pricing]))

(defmethod pricing/discount :tier/gold
  [_customer subtotal]
  (* subtotal 0.10M))

(defmethod pricing/discount :tier/staff
  [customer subtotal]
  (* subtotal (:customer/staff-rate customer 0.25M)))
