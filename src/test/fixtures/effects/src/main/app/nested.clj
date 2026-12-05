(ns app.nested)
(do (defn inner-a [e] (:calc/result e))
    (defn inner-b [e] 1))
