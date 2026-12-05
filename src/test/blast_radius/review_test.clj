(ns blast-radius.review-test
  "Unit tests for the verdict-gated review planner (`blast-radius.review`)."
  (:require
   [blast-radius.review :as review]
   [clojure.test :refer [deftest is testing]]))

(def ^:private result
  "seed --:k/a--> reader-1 --:k/b--> reader-2 --(call)--> caller-3
        \\--:k/a--> reader-1b
   other-seed --:k/b--> reader-2      (reader-2 has TWO producers of :k/b)"
  {:changes    [{:sym 'app/seed} {:sym 'app/other-seed}]
   :keywords   {:k/a {:producers #{'app/seed}}
                :k/b {:producers #{'app/reader-1}}
                :k/c {:producers #{'app/reader-1b}}}
   :candidates [{:file "r1.clj"
                 :affects [{:target-sym 'app/reader-1 :via-keywords #{:k/a} :hop 1 :rank 1.0}
                           {:target-sym 'app/reader-1b :via-keywords #{:k/a} :hop 1 :rank 2.0}]}
                {:file "r2.clj"
                 :affects [{:target-sym 'app/reader-2 :via-keywords #{:k/b} :hop 2 :rank 1.0}
                           {:target-sym 'app/reader-2c :via-keywords #{:k/c} :hop 2 :rank 1.0}]}
                {:file "c3.clj"
                 :affects [{:target-sym 'app/caller-3 :via-keywords #{} :stale-via #{'app/reader-2} :hop 3 :rank 0.5}]}]})

(defn- next-syms [p] (mapv :target-sym (:next p)))

(deftest no-verdicts-asks-for-hop-one
  (let [p (review/plan result)]
    (is (= ['app/reader-1b 'app/reader-1] (next-syms p)) "hop 1 only, highest rank first")
    (is (= ['app/reader-2 'app/reader-2c 'app/caller-3] (:pending p)))
    (is (empty? (:pruned p)))
    (is (= #{'app/seed} (:because (first (:next p)))))
    (is (false? (:done? p)))))

(deftest affected-verdict-releases-the-next-hop
  (let [p (review/plan result {'app/reader-1 :affected})]
    (is (= ['app/reader-1b 'app/reader-2] (next-syms p)))
    (is (= #{'app/reader-1} (:because (second (:next p)))))
    (is (= ['app/reader-2c 'app/caller-3] (:pending p)))))

(deftest clear-verdict-prunes-what-was-named-only-through-it
  (let [p (review/plan result {'app/reader-1 :clear 'app/reader-1b :affected})]
    (is (= ['app/reader-2c] (next-syms p)))
    (is (= ['app/reader-2 'app/caller-3] (mapv :target-sym (:pruned p))) "the whole subtree, transitively")
    (is (= #{'app/reader-1} (:cut-by (first (:pruned p)))))
    (is (= #{'app/reader-2} (:cut-by (second (:pruned p)))))
    (is (= {:named 5 :affected 1 :clear 1 :next 1 :pending 0 :pruned 2} (:counts p)))))

(deftest a-second-live-producer-keeps-a-candidate-alive
  (let [two (assoc-in result [:keywords :k/b :producers] #{'app/reader-1 'app/other-seed})
        p   (review/plan two {'app/reader-1 :clear 'app/reader-1b :clear})]
    (is (= ['app/reader-2] (next-syms p)) "still reachable from the other changed var")
    (is (= ['app/caller-3] (:pending p)))
    (is (= ['app/reader-2c] (mapv :target-sym (:pruned p))))))

(deftest plan-finishes-and-reports-strays
  (let [p (review/plan result {'app/reader-1 :clear 'app/reader-1b :clear 'app/nope :clear})]
    (is (true? (:done? p)))
    (is (= 3 (get-in p [:counts :pruned])))
    (is (= #{'app/nope} (:unknown-verdicts p))))
  (testing "a producer the output does not describe is never assumed clear"
    (let [p (review/plan (assoc-in result [:keywords :k/c :producers] #{'app/elsewhere})
                         {'app/reader-1b :clear})]
      (is (some #{'app/reader-2c} (next-syms p)))))
  (testing ":batch limits what is returned, not what is counted"
    (let [p (review/plan result {} {:batch 1})]
      (is (= ['app/reader-1b] (next-syms p)))
      (is (= 2 (get-in p [:counts :next]))))))
