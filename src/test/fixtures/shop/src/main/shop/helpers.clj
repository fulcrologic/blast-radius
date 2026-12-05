(ns shop.helpers)

(defn summarize
  "Pure helper used by a resolver."
  [n]
  (str "Invoice total: " n))
