(ns blast-radius.effects-test
  "End-to-end scenarios for coupling that travels through SIDE EFFECTS rather than through a
   call or a keyword in a var (design §32): dynamic dispatch, load-time registration, shared
   mutable state, auto-resolved keywords, values passed down to a writer — and for the
   dependence slice that tells a changed VALUE from a mere effect (§33).
   Fixture app: `fixtures/effects`."
  (:require
   [blast-radius.test-support :as t :refer [radius named affects changed-syms]]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :once (t/fixture-repo "fixtures/effects" {:ns-prefixes ["app."] :paths ["src/main"]}))

(def ^:private M "src/main/app/")

(deftest defmethod-is-a-unit-the-multimethod-calls
  (testing "a method defined in ANOTHER namespace than its multimethod"
    (let [result (radius "defmethod-cross-ns"
                         [[(str M "circle.clj") "(* 3 (:shape/r s) (:shape/r s))" "(* 4 (:shape/r s) (:shape/r s))"]])
          a      (affects result)]
      (is (= '#{app.circle/defmethod<shapes.area><shape.circle>} (changed-syms result))
          "the changed form is its own seed, not a phantom var")
      (is (= 1 (:hop (a 'app.shapes/area))) "the multimethod dispatches to it")
      (is (= '#{app.shapes/area} (:stale-via (a 'app.draw/total-area))) "so the multimethod's callers are stale")
      (is (not (contains? a 'app.circle/defmethod<shapes.area><shape.stored>))
          "a sibling method is not stale because another method changed")))
  (testing "a method in the multimethod's own namespace"
    (let [result (radius "defmethod-same-ns"
                         [[(str M "shapes.clj") "(* (:shape/side s) (:shape/side s))" "(* 2 (:shape/side s) (:shape/side s))"]])]
      (is (contains? (named result) 'app.draw/total-area))))
  (testing "ADDING a method is a new dispatch target"
    (let [result (radius "defmethod-added"
                         [[(str M "circle.clj") "(defmethod shapes/area :shape/stored"
                           "(defmethod shapes/area :shape/oval [s] 1)\n(defmethod shapes/area :shape/stored"]])]
      (is (contains? (changed-syms result) 'app.circle/defmethod<shapes.area><shape.oval>))
      (is (contains? (named result) 'app.draw/total-area)))))

(deftest keywords-inside-a-defmethod-count
  (testing "a method body READS: the writer of that key names the method"
    (let [n (named (radius "writer-of-key-read-in-defmethod"
                           [[(str M "draw.clj") "[{:shape/r r}]" "[{:shape/r (inc r)}]"]]))]
      (is (= #{:shape/r} (n 'app.circle/defmethod<shapes.area><shape.circle>)))
      (is (not (contains? n 'app.shapes/area)) "the dispatch key of the multimethod is a read, not supply")))
  (testing "a method body WRITES: it is a writer and its readers are named"
    (let [result (radius "defmethod-that-writes"
                         [[(str M "circle.clj") "{:shape/cached-area (:shape/r s)}" "{:shape/cached-area (inc (:shape/r s))}"]])]
      (is (true? (-> result :changes first :write-coupled?)))
      (is (= #{:shape/cached-area} ((named result) 'app.draw/show-cached))))))

(deftest protocol-implementations-are-reached-through-the-protocol-fn
  (testing "an inline method of a record"
    (let [result (radius "record-method"
                         [[(str M "proto.clj") "(put! [this v] (d/transact conn [{:store/value v}]))"
                           "(put! [this v] (d/transact conn [{:store/value (inc v)}]))"]])
          a      (affects result)]
      (is (= '#{app.proto/DbStore} (changed-syms result)))
      (is (= #{:store/value} (:via-keywords (a 'app.proto/read-store))) "the record's method writes")
      (is (= '#{app.proto/put!} (:stale-via (a 'app.proto/use-store))) "callers of the protocol fn are stale")))
  (testing "`extend-type` — a form that defines no var at all"
    (let [result (radius "extend-type"
                         [[(str M "proto.clj") "(put! [this v] (str this v))" "(put! [this v] (str v this))"]])]
      (is (= '#{app.proto/extend-type<String>} (changed-syms result)) "the change is seen")
      (is (contains? (named result) 'app.proto/use-store)))))

(deftest top-level-registration-is-a-unit
  (let [result (radius "toplevel-registration"
                       [[(str M "reg.clj") "{:evt/paid-at 1}" "{:evt/paid-at 2}"]])
        n      (named result)]
    (is (= '#{app.reg/reg!<evt.paid>} (changed-syms result)))
    (is (= #{:evt/paid-at} (n 'app.reg/read-paid)) "what the registered handler writes")
    (is (contains? n 'app.reg/fire!) "the code that dispatches the registered key")))

(deftest shared-mutable-state-is-a-data-edge
  (testing "an atom: its mutator reaches its readers"
    (let [edit   [[(str M "state.clj") "(* 2 v)" "(* 3 v)"]]
          result (radius "atom-writer" edit)]
      (is (= #{:state.app.state/cache} ((named result) 'app.state/recall)))
      (is (true? (-> result :changes first :write-coupled?)))
      (testing "ablated with rule :state-supply off"
        (is (empty? (named (radius "atom-writer-off" edit
                                   {:rules #{:write-path-supply :stale-producers :old-side-supply}})))))))
  (testing "a dynamic var: the code that rebinds it reaches the code that reads it"
    (let [n (named (radius "dynamic-binding"
                           [[(str M "state.clj") "(binding [*tenant* (str t)]" "(binding [*tenant* (str \"x\" t)]"]]))]
      (is (= #{:state.app.state/*tenant*} (n 'app.state/tenant-label)))
      (is (not (contains? n 'app.state/as-system))
          "another binder gives the var its own value; binding is not reading"))))

(deftest auto-resolved-keywords-are-supply
  (let [n (named (radius "auto-resolved"
                         [[(str M "auto.clj") "{::total v ::model/amount v}" "{::total (inc v) ::model/amount (inc v)}"]]))]
    (is (= #{:app.auto/total :app.model/amount} (n 'app.auto/read-auto))
        "`::k` and `::alias/k` resolve to the keywords the reader side records")))

(deftest comments-are-not-changes
  (let [result (radius "comment-only"
                       [[(str M "flow.clj") "(defn read-result [e] (:calc/result e))"
                         "(defn read-result [e] ;; a note\n  #_(ignored)\n  (:calc/result e))"]])]
    (is (empty? (:changes result)))))

(defn- frontier-line [result fragment]
  (some #(when (str/includes? % fragment) %) (get-in result [:run :recall-frontier])))

(deftest values-passed-down-to-a-writer-are-supply
  (testing "a changed var that constructs no keyword supplies what its callee writes"
    (let [edit   [[(str M "flow.clj") "(store! conn (* x 2))" "(store! conn (* x 3))"]]
          result (radius "pass-down" edit)
          a      (affects result)]
      (is (= #{:calc/result} (:via-keywords (a 'app.flow/read-result))))
      (is (= :value (:dependence (a 'app.flow/read-result))) "the changed value is the argument")
      (is (= '{:calc/result #{app.flow/store!}} (-> result :changes first :supply :passed-down)))
      (testing "ablated with :pass-down-depth 0"
        (is (not (contains? (named (radius "pass-down-off" edit {:pass-down-depth 0}))
                            'app.flow/read-result))))))
  (testing "a stale caller passes its changed callee's value down"
    (let [result (radius "pass-down-stale"
                         [[(str M "flow.clj") "(defn calc [x] (* x 10))" "(defn calc [x] (* x 11))"]])
          a      (affects result)]
      (is (= :value (:dependence (a 'app.flow/read-result))) "calc -> calc-and-store! -> store! -> :calc/result")
      (is (contains? (get-in result [:keywords :calc/result :producers]) 'app.flow/calc-and-store!))
      (testing "a caller that DISCARDS the value still reaches a writer, by effect only"
        (is (= #{:calc/flag} (:via-keywords (a 'app.flow/read-flag))) "named: flag-after-calc! is stale and writes")
        (is (= :effect (:dependence (a 'app.flow/read-flag))))
        (is (= :effect (get-in result [:keywords :calc/flag :dependence])))
        (is (< (:rank (a 'app.flow/read-flag)) (:rank (a 'app.flow/read-result))) "ranked below the value coupling")))))

(deftest dependence-slice-separates-value-from-effect
  (let [dep (fn [result sym] (:dependence ((affects result) sym)))]
    (testing "a helper whose result the producer discards perturbs nothing it outputs"
      (let [edit   [[(str M "res.clj") "(println \"LOG\" msg)" "(println \"LOG:\" msg)"]]
            result (radius "slice-log-helper" edit)]
        (is (= :value (dep result 'app.res/big)) "the direct caller runs the changed code")
        (is (= [:effect :effect :effect] (map #(dep result %) '[app.ui/A app.ui/B app.ui/C]))
            "still NAMED — the slice orders, it does not remove")
        (is (= {:effect 3 :value 1} (get-in result [:run :named-by-dependence])))
        (is (frontier-line result "effect-only couplings: 3 named"))
        (testing ":effect-only :skip leaves them out, and says so"
          (let [skipped (radius "slice-log-helper-skip" edit {:effect-only :skip})]
            (is (= '#{app.res/big} (set (keys (named skipped)))))
            (is (frontier-line skipped "effect-only couplings: 3 coupling(s)"))))
        (testing ":slicing false labels nothing"
          (is (nil? (dep (radius "slice-off" edit {:slicing false}) 'app.ui/A))))))
    (testing "a helper feeding ONE output key perturbs that key"
      (let [result (radius "slice-fmt-helper"
                           [[(str M "res.clj") "(defn fmt [x] (str x))" "(defn fmt [x] (str x \"!\"))"]])]
        (is (= [:value :effect :effect] (map #(dep result %) '[app.ui/A app.ui/B app.ui/C])))))
    (testing "a one-key edit of a producer perturbs that key"
      (let [result (radius "slice-one-key" [[(str M "res.clj") ":thing/b 2" ":thing/b 22"]])]
        (is (= [:effect :value :effect] (map #(dep result %) '[app.ui/A app.ui/B app.ui/C])))))))

(deftest definition-forms-declare-their-keyword
  (testing "a changed spec names the users of its key"
    (let [result (radius "spec-changed"
                         [[(str M "specs.clj") "(s/def :calc/result number?)" "(s/def :calc/result pos-int?)"]])]
      (is (= '#{app.specs/s.def<calc.result>} (changed-syms result)))
      (is (= #{:calc/result} ((named result) 'app.flow/read-result)))))
  (testing "a changed writer of that key does not name the spec"
    (let [n (named (radius "spec-writer"
                           [[(str M "flow.clj") "[{:calc/result 0}]" "[{:calc/result 1}]"]]))]
      (is (contains? n 'app.flow/read-result))
      (is (not (contains? n 'app.specs/s.def<calc.result>))))))

(deftest unreadable-source-falls-back-to-the-keyword-index
  (let [result (radius "backstop" [[(str M "flow.clj") "[{:calc/result 0}]" "[{:calc/result 2}]"]])]
    (is (= #{:calc/result} ((named result) 'app.nested/inner-a))
        "a var whose row range is not a readable form reads every keyword in it")
    (is (frontier-line result "unread source: 1 var(s)"))))

(deftest project-registrars-and-mutators-are-configurable
  (testing ":dispatch-edges — the dispatcher calls what is registered with it"
    (let [a (affects (radius "dispatch-edges"
                             [[(str M "reg.clj") "{:evt/paid-at 1}" "{:evt/paid-at 3}"]]
                             {:dispatch-edges '{app.reg/reg! app.reg/dispatch!}}))]
      (is (= '#{app.reg/reg!<evt.paid>} (:stale-via (a 'app.reg/dispatch!))))
      (is (contains? (:stale-via (a 'app.reg/fire!)) 'app.reg/dispatch!))))
  (testing ":state-mutators — a project fn that mutates its first argument"
    (let [edit [[(str M "state.clj") "(+ x n)" "(+ x n 1)"]]]
      (is (not (contains? (named (radius "mutator-unknown" edit)) 'app.state/hits-so-far)))
      (is (= #{:state.app.state/hits}
             ((named (radius "mutator-known" edit {:state-mutators ["bump!"]})) 'app.state/hits-so-far))))))

(deftest a-changed-ns-form-is-disclosed
  (let [result (radius "ns-form"
                       [[(str M "flow.clj") "(:require [datomic.api :as d])" "(:require [datomic.api :as d] [clojure.set])"]])]
    (is (= '#{app.flow/ns} (changed-syms result)))
    (is (frontier-line result "ns form changed in 1 namespace(s) (app.flow)"))))
