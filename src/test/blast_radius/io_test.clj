(ns blast-radius.io-test
  "Unit tests for the T3 syntactic role classifier (`blast-radius.io/classify-roles`) — in
   particular fix `:f6`: a keyword in QUERY position is a read, never production."
  (:require
   [blast-radius.io :as bio]
   [clojure.test :refer [deftest is testing]]))

(defn- roles
  ([src] (roles src {}))
  ([src opts] (bio/classify-roles src opts)))

(deftest construction-and-lookup-positions
  (let [r (roles "(defn f [{:invoice/keys [id]} x] (assoc {:out/k (:in/k x)} :out/v (get x :in/v)))")]
    (is (= #{:invoice/id} (:inputs r)))
    (is (= #{:out/k :out/v} (:outputs r)))
    (is (= #{:in/k :in/v} (:reads r))))
  (testing "an ambiguous position stays BOTH (recall-first)"
    (let [r (roles "(defn f [x] (send! x :msg/kind))")]
      (is (= #{:msg/kind} (:outputs r) (:reads r))))))

(deftest datalog-query-keywords-are-reads
  (let [r (roles "(defn f [db] (d/q '[:find ?e :where [?e :invoice/total ?t] [?e :invoice/status :status/open]] db))")]
    (is (= #{} (:outputs r)))
    (is (= #{:invoice/total :invoice/status :status/open} (:reads r))))
  (testing "the map form of a query too"
    (is (= #{} (:outputs (roles "(defn f [db] (d/q {:find '[?e] :where '[[?e :invoice/total]]} db))")))))
  (testing "tx-data next to a query is still construction"
    (is (= #{:invoice/paid?}
           (:outputs (roles "(defn f [c] (d/q '[:find ?e :where [?e :invoice/id]] c) [{:invoice/paid? true}])"))))))

(deftest datalog-rules-and-clauses-are-reads
  (testing "a rules vector passed as % has no :find, but only reads"
    (let [r (roles "(def missing-rule '[[(open ?c) [?e :employee/contracts ?c] [?c :contract/type :contract.type/indefinite] (missing? $ ?c :contract/end)]])")]
      (is (= #{} (:outputs r)))
      (is (= #{:employee/contracts :contract/type :contract.type/indefinite :contract/end} (:reads r)))))
  (testing "where clauses built apart from the :find"
    (is (= #{} (:outputs (roles "(defn w [x] (into '[[?e :invoice/status ?s]] x))")))))
  (testing "a data vector that does not start with a logic variable is still construction"
    (is (contains? (:outputs (roles "(defn t [e] [{:invoice/paid? true}])")) :invoice/paid?))))

(deftest lookup-refs-address-an-entity
  (let [r (roles "(defn save [c id] (transact c [{:electronic-purchase/company [:company/id id] :electronic-purchase/total 1}]))")]
    (is (= #{:electronic-purchase/company :electronic-purchase/total} (:outputs r)))
    (is (contains? (:reads r) :company/id)))
  (testing "a key list is not a lookup ref"
    (is (contains? (:outputs (roles "(defn k [t] (select-keys t [:tenant/id :tenant/name]))")) :tenant/name)))
  (testing "a map key :company/id still constructs it"
    (is (contains? (:outputs (roles "(defn mk [id] {:company/id id})")) :company/id))))

(deftest component-query-and-ident-are-reads
  (let [r (roles (str "(defsc Card [this {:invoice/keys [id] :as props}]"
                      " {:query [:invoice/id {:invoice/items (comp/get-query Item)}]"
                      "  :ident :invoice/number"
                      "  :initial-state {:invoice/draft? true}}"
                      " (dom/div (:invoice/summary props)))"))]
    (is (= #{:invoice/id} (:inputs r)))
    (is (= #{:invoice/draft?} (:outputs r)) "initial state IS constructed")
    (is (= #{:invoice/items :invoice/number :invoice/summary} (:reads r))))
  (testing "a project's own component macro is recognized by name"
    (is (= #{} (:outputs (roles "(defscreen S [this props] {:query [{:a/b [:c/d]}]} nil)"
                                {:component-macros #{"defscreen"}}))))))

(deftest sink-pull-patterns-are-reads
  (let [heads '{d/pull 1}]
    (testing "a literal pattern, including its JOIN keys (map-key position)"
      (let [r (roles "(defn f [db e] (d/pull db [:x/a {:x/b [:y/c]}] e))" {:pattern-heads heads})]
        (is (= #{} (:outputs r)))
        (is (= #{:x/a :x/b :y/c} (:reads r)))))
    (testing "thread-first shifts the argument index; `cond->` only for its form positions"
      (is (= #{} (:outputs (roles "(defn f [db e] (-> db (d/pull [:x/a {:x/b [:y/c]}] e)))" {:pattern-heads heads}))))
      (is (= #{:z/z} (:outputs (roles "(defn f [db x] (cond-> x true (d/pull [:p/a] 1) (d/pull db [:p/b] 2) (assoc :z/z 1)))"
                                      {:pattern-heads heads})))))
    (testing "a SYMBOL at the pattern position is reported for resolution"
      (is (= '#{pat} (:pattern-syms (roles "(defn f [db e] (d/pull db pat e))" {:pattern-heads heads})))))
    (testing "other arguments of the sink are untouched"
      (is (= #{:not/pattern} (:outputs (roles "(defn f [db] (d/pull db sel {:not/pattern 1}))" {:pattern-heads heads})))))
    (testing "without the sink context the keywords stay recall-first"
      (is (= #{:x/a :x/b :y/c} (:outputs (roles "(defn f [db e] (d/pull db [:x/a {:x/b [:y/c]}] e))")))))))

(deftest pattern-holding-def-is-all-reads
  (let [src "(def pat [:x/a {:x/b [:y/c]}])"]
    (is (= #{:x/a :x/b :y/c} (:outputs (roles src))))
    (is (= #{} (:outputs (roles src {:pattern-var? true}))))
    (is (= #{:x/a :x/b :y/c} (:reads (roles src {:pattern-var? true}))))
    (testing "only a plain `def` can be a pattern var"
      (is (= #{:x/a} (:outputs (roles "(defn mk [] {:x/a 1})" {:pattern-var? true})))))
    (testing "a def's vector value is not an argument vector"
      (is (= #{} (:inputs (roles "(def idents [{local :invoice/id}])")))))))

(deftest compared-keywords-are-reads
  (let [r (roles (str "(defn f [x] (if (= :status/open (:invoice/status x))"
                      " (case (:k/t x) :t/a :r/one :r/default)"
                      " (assoc x :invoice/flag (contains? x :invoice/due))))"))]
    (is (= #{:r/one :r/default :invoice/flag} (:outputs r)) "case RESULTS and the default are values")
    (is (every? (:reads r) [:status/open :t/a :invoice/due :invoice/status :k/t]))))

(deftest f6-can-be-ablated
  (is (= #{:invoice/total}
         (:outputs (roles "(defn f [db] (d/q '[:find ?e :where [?e :invoice/total]] db))" {:query-reads? false})))))
