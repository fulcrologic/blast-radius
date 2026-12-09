(ns tally.rates
  "Exchange rates, cached in an atom and refreshed over HTTP."
  (:require
   [clj-http.client :as http]
   [clojure.edn :as edn]))

(defonce rates (atom {"USD" 1M}))

(defn refresh!
  []
  (let [body (:body (http/get "https://rates.example.test/latest"))]
    (reset! rates (edn/read-string body))))

(defn rate-for
  [currency]
  (get @rates currency 1M))
