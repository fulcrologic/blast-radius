(ns tally.money
  "Pure arithmetic and formatting."
  (:require
   [tally.rates :as rates]))

(defn round2
  [amount]
  (.setScale (bigdec amount) 2 java.math.RoundingMode/HALF_UP))

(defn line-total
  [line]
  (* (:line/qty line) (:line/unit-price line)))

(defn tax-for
  [net rate]
  (round2 (* net rate)))

(defn fmt
  [amount currency]
  (str currency " " (round2 amount)))

(defn convert
  "Converts `amount` in `currency` to the base currency."
  [amount currency]
  (round2 (* amount (rates/rate-for currency))))
