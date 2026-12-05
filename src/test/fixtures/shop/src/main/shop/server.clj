(ns shop.server)

(defn apply-discount
  "Server-side handler: reads the params a client sends over the wire."
  [env params]
  (* 2 (:discount/amount params)))
