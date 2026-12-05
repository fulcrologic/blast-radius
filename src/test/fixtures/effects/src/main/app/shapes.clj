(ns app.shapes)
(defmulti area :shape/kind)
(defmethod area :shape/square [s] (* (:shape/side s) (:shape/side s)))
