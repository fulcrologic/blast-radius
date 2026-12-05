(ns shop.notes
  (:require [shop.db :as db]))

(defn clean
  "Pure helper."
  [s]
  (str s))

(defn add-note!
  "Writes through the project's facade, not the library."
  [conn eid text]
  (db/transact conn [{:db/id eid :note/text (clean text)}]))
