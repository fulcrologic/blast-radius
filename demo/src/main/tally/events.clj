(ns tally.events
  "A tiny event bus: handlers register at load time, `emit!` dispatches to them.")

(defonce handlers (atom {}))

(defn on!
  [event f]
  (swap! handlers update event (fnil conj []) f))

(defn emit!
  [event payload]
  (doseq [f (get @handlers event)]
    (f payload)))
