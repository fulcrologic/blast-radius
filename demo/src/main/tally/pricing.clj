(ns tally.pricing
  "Customer discounts. The rule per tier is a method, defined in `tally.pricing.tiers`.")

(defmulti discount
  "Returns the discount amount for `customer` on `subtotal`."
  (fn [customer _subtotal] (:customer/tier customer)))

(defmethod discount :default
  [_customer _subtotal]
  0M)

(defn discounted
  [customer subtotal]
  (- subtotal (discount customer subtotal)))
