(ns app.res
  (:require [com.wsscode.pathom3.connect.operation :as pco]))
(defn log! [msg] (println "LOG" msg))
(defn fmt [x] (str x))
(pco/defresolver big [env {:thing/keys [id]}]
  {::pco/input [:thing/id] ::pco/output [:thing/a :thing/b :thing/c]}
  (log! "resolving")
  {:thing/a (fmt id) :thing/b 2 :thing/c 3})
