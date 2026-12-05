(ns blast-radius.effects-test
  "End-to-end scenarios for coupling that travels through SIDE EFFECTS rather than through a
   call or a keyword in a var (design §32): dynamic dispatch, load-time registration, shared
   mutable state, auto-resolved keywords. Fixture app: `fixtures/effects`."
  (:require
   [blast-radius.test-support :as t :refer [radius named affects changed-syms]]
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
      (is (= #{:state.app.state/*tenant*} (n 'app.state/tenant-label))))))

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
