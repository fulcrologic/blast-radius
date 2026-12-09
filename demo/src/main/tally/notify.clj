(ns tally.notify
  "Outbound notices, behind a protocol."
  (:require
   [clj-http.client :as http]
   [tally.log :as log]))

(defprotocol Notifier
  (send! [this notice]))

(defrecord EmailNotifier [endpoint]
  Notifier
  (send! [_ notice]
    (http/post endpoint {:form-params {:kind    (name (:notice/kind notice))
                                       :invoice (str (:notice/invoice notice))}})))

(extend-type nil
  Notifier
  (send! [_ notice]
    (log/info! "notice dropped" (:notice/kind notice))))

(def default-notifier (->EmailNotifier "https://mail.example.test/send"))

(defn overdue-reminder!
  [notifier invoice]
  (send! notifier {:notice/kind :notice/overdue :notice/invoice (:invoice/id invoice)}))
