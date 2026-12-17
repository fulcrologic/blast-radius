(ns blast-radius.infer-test
  "Unit tests for inferred writes (`blast-radius.infer`, design §21)."
  (:require
   [blast-radius.infer :as infer]
   [clojure.test :refer [deftest is testing]]))

(def ^:private graph {:call-in {'app/save! #{'app.ui/report 'app/job}}})

(def ^:private profiles
  {'app/save!     {:outputs #{}}
   'app.ui/report {:outputs #{:company/disabled? :subscription-period/end-date}}
   'app/job       {:outputs #{:job/status}}})

(deftest a-caller-contributes-what-it-hands-the-writer
  (testing "unscoped: every keyword a caller constructs anywhere"
    (is (= #{:company/disabled? :subscription-period/end-date :job/status}
           (infer/infer-writes 'app/save! graph profiles))))
  (testing "scoped to the call's arguments; a caller whose call cannot be located keeps them all"
    (is (= #{:company/disabled? :job/status}
           (infer/infer-writes 'app/save! graph profiles
                               (fn [caller _] (when (= 'app.ui/report caller) #{:company/disabled?})))))))
