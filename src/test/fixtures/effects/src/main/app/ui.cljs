(ns app.ui
  (:require [com.fulcrologic.fulcro.components :as comp :refer [defsc]]))
(defsc A [this props] {:query [:thing/id :thing/a]} nil)
(defsc B [this props] {:query [:thing/id :thing/b]} nil)
(defsc C [this props] {:query [:thing/id :thing/c]} nil)
