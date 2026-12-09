(ns tally.legacy
  "Kept for the old importer. The functions are defined inside a conditional.")

(when-not (System/getProperty "tally.no-legacy")
  (defn legacy-total [invoice]
    (:invoice/total invoice))
  (defn legacy-number [invoice] (:invoice/number invoice)))
