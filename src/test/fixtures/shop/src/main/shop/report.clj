(ns shop.report
  (:require [datomic.api :as d]))

(defn aging-report
  "Pure reader: reads persisted totals."
  [db]
  (->> (d/q '[:find [(pull ?e [*]) ...] :where [?e :invoice/id]] db)
       (map (fn [inv] {:label (str (:invoice/total inv))
                       :open? (= :open (:invoice/status inv))}))))
