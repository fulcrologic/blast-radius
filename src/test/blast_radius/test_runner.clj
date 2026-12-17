(ns blast-radius.test-runner
  "Dependency-free `clojure.test` entry point: `clojure -M:test`."
  (:require
   [blast-radius.blast-test]
   [blast-radius.cli-test]
   [blast-radius.config-test]
   [blast-radius.demo-test]
   [blast-radius.effects-test]
   [blast-radius.infer-test]
   [blast-radius.io-test]
   [blast-radius.review-test]
   [blast-radius.scenarios-test]
   [blast-radius.slice-test]
   [clojure.test :as t]))

(defn -main
  "Runs every test namespace and exits non-zero on any failure or error."
  [& _]
  (let [result (t/run-tests 'blast-radius.blast-test 'blast-radius.cli-test 'blast-radius.config-test
                            'blast-radius.demo-test 'blast-radius.effects-test
                            'blast-radius.infer-test 'blast-radius.io-test
                            'blast-radius.review-test 'blast-radius.scenarios-test
                            'blast-radius.slice-test)]
    (shutdown-agents)
    (System/exit (if (t/successful? result) 0 1))))
