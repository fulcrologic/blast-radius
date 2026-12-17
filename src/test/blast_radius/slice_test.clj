(ns blast-radius.slice-test
  "Unit tests for the intra-var dependence slicer (`blast-radius.slice`, design §33)."
  (:require
   [blast-radius.slice :as slice]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(defn- dep
  ([src origins] (dep src origins nil))
  ([src origins opts] (slice/dependence (slice/index-form src) origins opts)))

(defn- edit
  "Slices `src` for the change that turned `old` into `new` inside it."
  [src old new]
  (let [before (slice/index-form (str/replace src new old))
        after  (slice/index-form src)]
    (slice/dependence after {:nodes (slice/changed-nodes before after)})))

(def ^:private resolver
  "(pco/defresolver big [env {:thing/keys [id]}]
     {::pco/input [:thing/id] ::pco/output [:thing/a :thing/b :thing/c]}
     (log! \"resolving\")
     {:thing/a (fmt id) :thing/b 2 :thing/c 3})")

(deftest a-discarded-statement-reaches-nothing
  (let [d (dep resolver {:symbols ["log!"]})]
    (is (:found? d))
    (is (empty? (:keys d)))
    (is (nil? (:return d)))
    ;; the stale callee is where the perturbation comes FROM: nothing perturbed is handed to it
    (is (empty? (:calls d)))))

(deftest a-map-entry-confines-the-taint-to-its-key
  (is (= {:keys #{:thing/a} :return :contained}
         (select-keys (dep resolver {:symbols ["fmt"]}) [:keys :return])))
  (testing "a structural diff finds the edited value"
    (is (= {:keys #{:thing/b} :return :contained}
           (select-keys (edit resolver ":thing/b 1" ":thing/b 2") [:keys :return]))))
  (testing "an added entry perturbs its own key only"
    (is (= #{:k/b} (:keys (edit "(defn f [x] {:k/a 1 :k/b x})" "{:k/a 1}" "{:k/a 1 :k/b x}")))))
  (testing "namespaced maps and nested entries"
    (is (= #{:order/total} (:keys (dep "(defn f [v] #:order{:total (h v) :other 1})" {:symbols ["h"]}))))
    (is (= #{:inv/items :item/price}
           (:keys (dep "(defn f [v] {:inv/id 1 :inv/items [{:item/price (h v) :item/sku 2}]})"
                       {:symbols ["h"]})))
        ":item/sku sits beside the taint, not under it")))

(deftest taint-follows-local-bindings
  (is (= #{:k/a} (:keys (dep "(defn f [x] (let [a (h x)] {:k/a a :k/b 1}))" {:symbols ["h"]}))))
  (is (= #{:k/a} (:keys (dep "(defn f [x] (let [{:keys [p]} (h x)] {:k/a p :k/b 1}))" {:symbols ["h"]}))))
  (testing "a mutable local a tainted call may have changed"
    (is (= #{:k/a} (:keys (dep "(defn f [x] (let [acc (atom [])] (swap! acc conj (h x)) {:k/a @acc :k/b 1}))"
                               {:symbols ["h"]})))))
  (testing "a literal bound to a local and handed to a tainted call is mixed"
    (is (= #{:k/a} (:keys (dep "(defn f [x] (let [m {:k/a 1}] (h m)))" {:symbols ["h"]}))))))

(deftest unknown-calls-mix-and-known-builders-do-not
  (testing "assoc / merge / threading keep sibling entries independent"
    (is (= #{:k/b} (:keys (dep "(defn f [x] (assoc {:k/a 1} :k/b (h x)))" {:symbols ["h"]}))))
    (is (= #{:k/b} (:keys (dep "(defn f [x] (-> {:k/a 1} (assoc :k/b (h x)) (dissoc :k/z)))" {:symbols ["h"]})))))
  (testing "an unknown step after the taint mixes everything threaded through it"
    (let [d (dep "(defn f [x] (-> {:k/a 1} (assoc :k/b (h x)) finalize))" {:symbols ["h"]})]
      (is (= #{:k/a :k/b} (:keys d)))
      (is (= :opaque (:return d)))
      (is (contains? (:calls d) 'finalize))))
  (testing "a write sink stores a literal as given"
    (let [src "(defn f [conn x] (d/transact conn [{:k/a (h x) :k/b 1}]))"]
      (is (= #{:k/a :k/b} (:keys (dep src {:symbols ["h"]}))) "unknown call: mixed")
      (is (= #{:k/a} (:keys (dep src {:symbols ["h"]} {:sink-names #{"transact"}})))))))

(deftest a-tainted-test-controls-its-branches
  (let [d (dep "(defn f [conn x] (when (h x) (d/transact conn [{:k/a 1}])) {:k/b 2})" {:symbols ["h"]})]
    (is (= #{:k/a} (:keys d)) "whether the write happens depends on the taint")
    (is (contains? (:calls d) 'd/transact))
    (is (nil? (:return d)) "the `when` is a statement; the returned map is independent")))

(deftest calls-that-receive-the-taint-are-reported
  (let [d (dep "(defn compute-and-store! [conn x] (store! conn (calc x)))" {:symbols ["calc"]})]
    (is (contains? (:calls d) 'store!))
    (is (= :opaque (:return d))))
  (testing "inside a discarded loop body"
    (let [d (dep "(defn f [conn xs] (doseq [x xs] (store! conn (calc x))) :done)" {:symbols ["calc"]})]
      (is (contains? (:calls d) 'store!))
      (is (nil? (:return d))))))

(deftest keyword-and-parameter-origins
  (testing "a perturbed keyword enters where it is read"
    (is (= #{:k/b} (:keys (dep "(defn f [e] {:k/b (:k/a e) :k/c 1})" {:keywords #{:k/a}}))))
    (is (= #{:thing/a} (disj (:keys (dep resolver {:keywords #{:thing/id}})) :??_pco_??/input))
        "through a destructured parameter"))
  (testing "a map key WRITES the keyword; with no read site the origin is not located"
    (is (false? (:found? (dep "(defn f [e] {:k/a 1})" {:keywords #{:k/a}})))))
  (testing "a keyword that only appears in a data literal is consumed out of sight"
    (is (false? (:found? (dep "(defsc A [this props] {:query [:k/a]} nil)" {:keywords #{:k/a}})))))
  (testing "parameters"
    (is (= #{:calc/result} (:keys (dep "(defn store! [conn v] (d/transact conn [{:calc/result v}]))"
                                       {:params? true}))))
    (is (false? (:found? (dep "(def x 1)" {:params? true}))))))

(deftest what-cannot-be-located-is-not-sliced
  (is (false? (:found? (dep "(defn f [x] x)" {:symbols ["h"]}))))
  (is (false? (:found? (dep "(defn f [x] (g x))" {:symbols ["g" "h"]}))) "one of two callees is out of sight"))

(deftest shapes-that-are-not-understood-are-opaque
  (testing "an unknown defining macro: everything in it reaches its value"
    (let [d (dep "(defmutation m [p] (action [env] (swap! st assoc :k/a (h p))) (remote [env] true))"
                 {:symbols ["h"]})]
      (is (= :opaque (:return d)))
      (is (contains? (:keys d) :k/a))))
  (testing ":function-macros teaches the slicer a project `defn`"
    (let [src "(defhandler f [x] (h x) {:k/a 1})"]
      (is (= :opaque (:return (dep src {:symbols ["h"]}))))
      (is (nil? (:return (dep src {:symbols ["h"]} {:function-macros #{"defhandler"}}))))))
  (testing "multi-arity and method bodies"
    (is (= #{:k/a} (:keys (dep "(defn f ([x] (f x 1)) ([x y] {:k/a (h y) :k/b x}))" {:symbols ["h"]}))))
    (let [d (dep "(defrecord R [conn] P (put! [this v] {:k/a (h v) :k/b 1}))" {:symbols ["h"]})]
      (is (= #{:k/a} (:keys d)))
      (is (= :opaque (:return d)) "a record is not a function: its value is opaque"))
    (is (nil? (:return (dep "(defrecord R [conn] P (put! [this v] (h v) {:k/a 1}))" {:symbols ["h"]})))
        "a method body's statements are discarded like a function's")))

(deftest changed-nodes-aligns-prefix-and-suffix
  (let [ids (fn [old new] (let [o (slice/index-form old) n (slice/index-form new)]
                            (mapv #(:val ((:nodes n) %)) (slice/changed-nodes o n))))]
    (is (= [] (ids "(defn f [x] (g x))" "(defn f [x]\n  (g x))")))
    (is (= [3] (ids "(defn f [x] (g x 2))" "(defn f [x] (g x 3))")))
    (is (= ['y] (ids "(defn f [x] (g x))" "(defn f [x] (g x y))")) "an insertion")
    (is (= [nil] (ids "(defn f [x] (g x y))" "(defn f [x] (g x))")) "a removal marks the enclosing form")))

(deftest a-call-made-for-its-effect-returns-nothing
  (testing "what is handed to a printing function goes no further"
    (let [d (edit "(defn info! [msg] (println \"[info]\" msg))" "\"INFO\"" "\"[info]\"")]
      (is (:found? d))
      (is (nil? (:return d)))
      (is (empty? (:calls d)))))
  (testing "a configured void call in tail position is not a returned value"
    (let [src "(defn save! [x] (log/info \"saving\" (fmt x)))"]
      (is (= :opaque (:return (dep src {:symbols ["fmt"]}))))
      (is (nil? (:return (dep src {:symbols ["fmt"]} {:void-calls #{"log/info"}})))))))

(deftest a-registration-form-confines-the-taint
  (let [src "(bus/on! :evt/paid (fn [e] (store! [{:inv/paid-at (now) :inv/status :paid}])))"
        d   (dep src {:symbols ["now"]} {:sink-names #{"store!"}})]
    (testing "the key written from the changed value, and the key the handler is registered under"
      (is (= #{:inv/paid-at :evt/paid} (:keys d))))
    (testing "the registrar is handed the handler"
      (is (contains? (:calls d) 'bus/on!)))))

(deftest a-stale-callee-is-not-handed-its-own-result
  (let [d (dep "(defn f [conn x] (store! conn {:a/b (calc x)}))" {:symbols ["calc"]} {:sink-names #{"store!"}})]
    (is (= #{:a/b} (:keys d)))
    (is (contains? (:calls d) 'store!))
    (is (not (contains? (:calls d) 'calc)))))

(deftest a-rebound-var-is-handed-the-value
  (let [d (dep "(defn with-tenant [t f] (binding [*tenant* (pick t)] (f)))" {:symbols ["pick"]})]
    (is (contains? (:calls d) '*tenant*))))

(deftest keywords-handed-to-a-call
  (let [handed #(slice/keywords-handed-to (slice/index-form %) #{"save!"})]
    (testing "only what goes into the call's arguments"
      (is (= #{:inv/total}
             (handed "(defn f [c x] (let [s (fmt {:report/col 1})] (save! c {:inv/total x})))"))))
    (testing "through a local, one step"
      (is (= #{:inv/total :inv/paid?}
             (handed "(defn f [c x] (let [m {:inv/total x :inv/paid? true} y {:other/k 1}] (save! c m)))"))))
    (testing "through a threading form"
      (is (= #{:inv/total}
             (handed "(defn f [c x] (-> {:inv/total x} (save! c)))"))))
    (testing "no such call: nil, the caller cannot be scoped"
      (is (nil? (handed "(defn f [c x] (apply other c [x]))"))))))

