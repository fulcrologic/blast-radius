(ns tally.export
  "Nightly export to the warehouse. Field names arrive as strings from a mapping file, so the
   attributes it reads are built at runtime."
  (:require
   [next.jdbc :as jdbc]))

(defn field
  [invoice field-name]
  (get invoice (keyword "invoice" field-name)))

(defn export!
  [ds invoice]
  (jdbc/execute! ds ["insert into invoices (number, total) values (?, ?)"
                     (field invoice "number")
                     (field invoice "total")]))
