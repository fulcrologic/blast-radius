(ns shop.stock)

(defn notes-report
  "Reads the attributes the audit's pull patterns merely ASK for."
  [inv]
  [(:invoice/notes inv)
   (map :line/sku (:invoice/lines inv))
   (map :line/qty (:invoice/lines inv))])

(defn audit-rows
  "Reads what the audit WRITES."
  [row]
  (str (:audit/note row) (:audit/lines row)))

(defn export-size
  "Reads what the export WRITES."
  [e]
  (count (:export/status e)))

(defn note-size
  "Reads what the notes facade writes."
  [n]
  (count (:note/text n)))
