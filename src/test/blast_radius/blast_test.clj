(ns blast-radius.blast-test
  "Unit tests for the T6 fixpoint (`blast-radius.blast`) over hand-built graphs — the
   supply-side role rules (design §10 / §30) and the derivation they record."
  (:require
   [blast-radius.blast :as blast]
   [clojure.test :refer [deftest is testing]]))

(defn- call-graph
  "Builds `{:call-in :call-out}` from `[caller callee]` pairs."
  [& edges]
  (reduce (fn [g [from to]]
            (-> g
                (update-in [:call-out from] (fnil conj #{}) to)
                (update-in [:call-in to] (fnil conj #{}) from)))
          {:call-in {} :call-out {}}
          edges))

(defn- readers
  "Builds an attribute graph `{K {:consumers #{var}}}` from `{K [var …]}`."
  [m]
  (into {} (map (fn [[k vs]] [k {:consumers (set vs)}])) m))

(defn- reach
  ([cg ag profiles seeds] (reach cg ag profiles seeds {}))
  ([cg ag profiles seeds opts] (blast/fixpoint-reach cg ag profiles seeds opts)))

(deftest pure-writer-seed-supplies-its-readers
  (testing "a changed var that only WRITES (no read sink) reaches the readers of what it writes"
    (let [profiles {'app/save! {:outputs #{:inv/total} :writes #{:inv/total} :writer? true :write-path? true}}
          r        (reach (call-graph) (readers {:inv/total ['app/report]}) profiles ['app/save!])]
      (is (= #{'app/report} (:reached r)))
      (is (= {'app/report #{:inv/total}} (:via r)))
      (is (= 1 (get-in r [:hop 'app/report]))))))

(deftest pure-reader-seed-has-no-data-blast
  (testing "a changed var that calls a :source? READ sink but is not write-coupled seeds no data edge"
    (let [profiles {'app/report {:outputs #{:inv/id} :source? true}}
          ag       (readers {:inv/id ['app/a 'app/b]})
          r        (reach (call-graph) ag profiles ['app/report])]
      (is (empty? (:reached r)))
      (is (false? (get-in r [:seed-supply 'app/report :coupled?])))
      (is (= #{:inv/id} (get-in r [:seed-supply 'app/report :withheld])))
      (testing "with the :write-path-supply rule off, the legacy :source? gate applies"
        (is (= #{'app/a 'app/b}
               (:reached (reach (call-graph) ag profiles ['app/report] {:rules #{}}))))))))

(deftest seed-is-write-coupled-through-a-producing-caller
  (testing "a tx-data builder is supply because a stale caller persists what it returns"
    (let [cg       (call-graph ['app/save! 'app/build])
          ag       (readers {:inv/status ['app/s-reader] :inv/total ['app/t-reader]})
          profiles {'app/build {:outputs #{:inv/status}}
                    'app/save! {:writes #{:inv/total} :writer? true :write-path? true}}
          r        (reach cg ag profiles ['app/build])]
      (is (= #{'app/save! 'app/s-reader 'app/t-reader} (:reached r)))
      (is (= #{'app/save!} (:call-reached r)))
      (is (= #{'app/build} (get-in r [:stale-via 'app/save!])))
      (testing "the stale writer's own writes are re-derived one hop further out"
        (is (= 1 (get-in r [:hop 'app/s-reader])))
        (is (= 2 (get-in r [:hop 'app/t-reader])))
        (is (= #{'app/save!} (get-in r [:kw-producers :inv/total]))))
      (testing "with the :stale-producers rule off, the caller is call-reached but re-derives nothing"
        (is (= #{'app/save! 'app/s-reader}
               (:reached (reach cg ag profiles ['app/build] {:rules #{:write-path-supply}}))))))))

(deftest stale-declared-producer-crosses-the-wire
  (testing "a changed pure helper reaches the client readers of its calling resolver's output"
    (let [profiles {'app/fmt      {}
                    'app/resolver {:declared-outputs #{:inv/summary} :source? true}}
          r        (reach (call-graph ['app/resolver 'app/fmt])
                          (readers {:inv/summary ['ui/Card]})
                          profiles ['app/fmt])]
      (is (= #{'app/resolver 'ui/Card} (:reached r)))
      (is (= #{'app/fmt} (get-in r [:origins 'ui/Card]))))))

(deftest disappeared-production-reaches-its-readers
  (let [ag  (readers {:inv/badge ['ui/Chip] :inv/kept ['ui/Other]})
        old {:declared-outputs #{:inv/badge} :coupled? true}]
    (testing "a REMOVED producer (no new-side profile) seeds its old supply"
      (let [r (reach (call-graph) ag {} ['app/gone] {:old-profiles {'app/gone old}})]
        (is (= #{'ui/Chip} (:reached r)))
        (is (= #{:inv/badge} (get-in r [:seed-supply 'app/gone :disappeared])))))
    (testing "a surviving producer that stops producing K still reaches K's readers"
      (let [r (reach (call-graph) ag
                     {'app/res {:declared-outputs #{:inv/kept}}} ['app/res]
                     {:old-profiles {'app/res {:declared-outputs #{:inv/kept :inv/badge} :coupled? true}}})]
        (is (= #{'ui/Chip 'ui/Other} (:reached r)))
        (is (= #{:inv/badge} (get-in r [:seed-supply 'app/res :disappeared])))
        (is (= #{:inv/kept} (get-in r [:seed-supply 'app/res :retained])))))
    (testing "an ADDED producer's supply is all :appeared"
      (let [r (reach (call-graph) ag
                     {'app/new {:declared-outputs #{:inv/badge}}} ['app/new]
                     {:old-profiles {'app/new {}}})]
        (is (= #{:inv/badge} (get-in r [:seed-supply 'app/new :appeared])))))
    (testing "with the :old-side-supply rule off, the vanished production is not seeded"
      (is (empty? (:reached (reach (call-graph) ag {} ['app/gone]
                                   {:rules        #{:write-path-supply :stale-producers}
                                    :old-profiles {'app/gone old}})))))))

(deftest derived-data-cascade-records-hops
  (testing "a reached reader that is itself a producer re-derives; pure readers terminate"
    (let [profiles {'app/save!  {:outputs #{:inv/items} :writes #{:inv/items} :writer? true :write-path? true}
                    'app/derive {:writes #{:doc/total :inv/id} :writer? true :write-path? true}}
          ag       (readers {:inv/items ['app/derive] :doc/total ['app/ledger] :inv/id ['app/everything]})
          dict     {:keywords {:inv/id {:class :identity}}}
          r        (reach (call-graph) ag profiles ['app/save!] {:dictionary dict})]
      (is (= #{'app/derive 'app/ledger} (:reached r)))
      (is (= {'app/derive 1 'app/ledger 2} (select-keys (:hop r) ['app/derive 'app/ledger])))
      (testing "F3: an identity key is not re-injected by a cascade intermediate"
        (is (not (contains? (:perturbed r) :inv/id)))))))

(deftest seed-reached-only-by-its-own-keyword-is-not-a-candidate
  (let [profiles {'app/save! {:outputs #{:inv/total} :writer? true :write-path? true}}
        r        (reach (call-graph) (readers {:inv/total ['app/save! 'app/report]}) profiles ['app/save!])]
    (is (= #{'app/report} (:reached r)))))

(deftest blast-radius-output-carries-provenance
  (let [profiles {'app/a      {:file "a.clj" :outputs #{:k/a} :writer? true :write-path? true}
                  'app/b      {:file "b.clj" :outputs #{:k/b} :writer? true :write-path? true}
                  'app/a-read {:file "ra.clj"}
                  'app/b-read {:file "rb.clj"}}
        result   (blast/blast-radius
                  {:changed         [{:sym 'app/a :file "a.clj" :status :modified :line-range [1 2]}
                                     {:sym 'app/b :file "b.clj" :status :added :line-range [1 2]}]
                   :call-graph      (call-graph)
                   :attribute-graph (readers {:k/a ['app/a-read] :k/b ['app/b-read]})
                   :io-profiles     profiles
                   :dictionary      {:idf {:k/a 1.0 :k/b 1.0}}
                   :old-profiles    {'app/a {:outputs #{:k/a} :coupled? true} 'app/b {}}})
        by-file  (into {} (map (juxt :file identity)) (:candidates result))]
    (testing "each affected file names only the change(s) it is reachable from"
      (is (= ['app/a] (mapv :sym (:change (by-file "ra.clj")))))
      (is (= ['app/b] (mapv :sym (:change (by-file "rb.clj"))))))
    (testing "the graph delta is described once and feeds ranking (ordering only)"
      (is (= {:producers #{'app/b} :hop 0 :delta :appeared} (get-in result [:keywords :k/b])))
      (is (= :adds (get-in (by-file "rb.clj") [:affects 0 :rank-why :delta-role])))
      (is (= :produces (get-in (by-file "ra.clj") [:affects 0 :rank-why :delta-role])))
      (is (> (:rank (by-file "rb.clj")) (:rank (by-file "ra.clj")))))
    (testing "the named set is complete and the frontier is always present"
      (is (= 2 (get-in result [:run :named-count])))
      (is (= {1 2} (get-in result [:run :named-by-hop])))
      (is (seq (get-in result [:run :recall-frontier]))))))

(deftest trust-list-still-excludes-declared-keywords
  (let [profiles {'app/a {:file "a.clj" :outputs #{:k/a :k/hub} :writer? true :write-path? true}
                  'app/r {:file "r.clj"}
                  'app/h {:file "h.clj"}}
        run      (fn [trust]
                   (blast/blast-radius
                    {:changed         [{:sym 'app/a :file "a.clj" :status :modified}]
                     :call-graph      (call-graph)
                     :attribute-graph (readers {:k/a ['app/r] :k/hub ['app/h]})
                     :io-profiles     profiles
                     :dictionary      {}
                     :trust-list      trust}))]
    (is (= 2 (get-in (run {}) [:run :named-count])))
    (let [trusted (run {:keywords #{:k/hub}})]
      (is (= 1 (get-in trusted [:run :named-count])))
      (is (= 1 (get-in trusted [:run :trust-list-excluded])))
      (is (some #(re-find #"trust-list excluded 1" %) (get-in trusted [:run :recall-frontier]))))))

(deftest reader-callers-is-opt-in
  (let [cg       (call-graph ['app/persist! 'app/read-total] ['app/main 'app/persist!])
        ag       (readers {:inv/total ['app/read-total] :doc/copy ['app/copy-reader]})
        profiles {'app/save!    {:outputs #{:inv/total} :writer? true :write-path? true}
                  'app/persist! {:writes #{:doc/copy} :writer? true :write-path? true}}
        on       (conj blast/default-rules :reader-callers)]
    (testing "default: the cascade stops at the data-reached reader"
      (let [r (reach cg ag profiles ['app/save!])]
        (is (= #{'app/read-total} (:reached r)))
        (is (empty? (:reader-callers r)))))
    (testing "on: the reader's callers are stale and a producing caller re-derives"
      (let [r (reach cg ag profiles ['app/save!] {:rules on})]
        (is (= #{'app/read-total 'app/persist! 'app/main 'app/copy-reader} (:reached r)))
        (is (= #{'app/persist! 'app/main} (:reader-callers r)))
        (is (empty? (:call-reached r)) "kept apart from the seeds' own call closure")
        (is (= #{'app/read-total} (get-in r [:stale-via 'app/persist!])))
        (is (= {'app/read-total 1 'app/persist! 2 'app/main 3 'app/copy-reader 3}
               (select-keys (:hop r) ['app/read-total 'app/persist! 'app/main 'app/copy-reader])))
        (is (= #{'app/save!} (get-in r [:origins 'app/copy-reader])))))
    (testing "F5: the walk does not continue through a `def` registry"
      (let [r (reach cg ag profiles ['app/save!] {:rules on :gate-vars #{'app/persist!}})]
        (is (contains? (:reached r) 'app/persist!))
        (is (not (contains? (:reached r) 'app/main)))))))

(deftest builder-supplies-what-a-nearby-caller-hands-to-a-writer
  ;; orchestrate! -> build (pure, constructs :inv/total), orchestrate! -> store! (writer);
  ;; build -> round (the changed helper)
  (let [cg       (call-graph ['app/orchestrate! 'app/build] ['app/orchestrate! 'app/store!] ['app/build 'app/round])
        profiles {'app/round        {}
                  'app/build        {:outputs #{:inv/total}}
                  'app/orchestrate! {:write-path? true}
                  'app/store!       {:writer? true :write-path? true}}
        ag       (readers {:inv/total ['app/report]})]
    (testing "caller-writers finds the caller that hands values to a writer"
      (is (= {'app/orchestrate! #{'app/store!}} (blast/caller-writers cg profiles 'app/build 2 #{})))
      (is (empty? (blast/caller-writers cg profiles 'app/build 0 #{}))))
    (testing "a changed builder is on the supply side"
      (let [r (reach cg ag profiles ['app/build])]
        (is (get-in r [:seed-supply 'app/build :coupled?]))
        (is (contains? (:reached r) 'app/report))))
    (testing "a builder that is only STALE supplies what it constructs, recorded as :built-for"
      (let [r (reach cg ag profiles ['app/round])]
        (is (contains? (:reached r) 'app/report))
        (is (= #{'app/build} (get-in r [:kw-producers :inv/total])))
        (is (= {:writers #{'app/store!} :through #{'app/orchestrate!}}
               (get-in r [:built-for 'app/build :inv/total])))))
    (testing "ablating the rule restores the pure-reader prune"
      (let [rules (disj blast/default-rules :builder-supply)]
        (is (not (contains? (:reached (reach cg ag profiles ['app/build] {:rules rules})) 'app/report)))
        (is (not (contains? (:reached (reach cg ag profiles ['app/round] {:rules rules})) 'app/report)))))))

(deftest pass-down-reaches-through-the-function-that-names-the-attribute
  ;; handler -> record! (constructs :pay/amount) -> audit! (writer, constructs :audit/at)
  (let [cg       (call-graph ['app/handler 'app/record!] ['app/record! 'app/audit!])
        profiles {'app/handler {:write-path? true}
                  'app/record! {:outputs #{:pay/amount} :write-path? true}
                  'app/audit!  {:outputs #{:audit/at} :writer? true :write-path? true}}
        pd       (blast/pass-down-keys cg profiles 'app/handler 2 #{} #(set (:outputs %)) false)]
    (is (= {:writers #{'app/audit!} :through #{'app/record!} :builders #{'app/record!}}
           (get pd :pay/amount)))
    (is (= {:writers #{'app/audit!} :through #{'app/record!}} (get pd :audit/at)))
    (is (empty? (blast/pass-down-keys cg profiles 'app/handler 1 #{} #(set (:outputs %)) false)))))
