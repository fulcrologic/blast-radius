(ns blast-radius.demo-test
  "Runs the demo scenarios (`demo/scenarios.edn`, the made-up `tally` app) through the real
   pipeline and holds each to what it says it expects. A scenario that documents a gap
   (`:gap`) asserts the gap too — `:not-named`, and the frontier line that discloses it — so a
   change that closes one, or opens another, shows up here."
  (:require
   [blast-radius.demo :as demo]
   [clojure.test :refer [deftest is testing]]))

(deftest every-demo-scenario-holds
  (let [repo      (demo/sandbox!)
        scenarios (demo/scenarios)]
    (is (apply distinct? (map :name scenarios)))
    (doseq [scenario scenarios]
      (testing (:name scenario)
        (is (seq (:expect scenario)) "states an expectation")
        (doseq [{:keys [ok? what]} (:checks (demo/run-scenario repo scenario))]
          (is ok? what))))))
