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

(deftest plumbing-keywords-report-high-risk-instead-of-fanning-out
  (let [profiles {'app/a {:file "a.clj" :outputs #{:k/a :k/conn} :writer? true :write-path? true}
                  'app/r {:file "r.clj"}
                  'app/h1 {:file "h1.clj"}
                  'app/h2 {:file "h2.clj"}}
        run      (fn [plumbing]
                   (blast/blast-radius
                    {:changed           [{:sym 'app/a :file "a.clj" :status :modified}]
                     :call-graph        (call-graph)
                     :attribute-graph   (readers {:k/a ['app/r] :k/conn ['app/h1 'app/h2]})
                     :io-profiles       profiles
                     :dictionary        {}
                     :plumbing-keywords plumbing
                     :wide-threshold    2}))]
    (testing "without a declaration the plumbing keyword fans out, and is suggested as wide"
      (let [r (run #{})]
        (is (= 3 (get-in r [:run :named-count])))
        (is (empty? (get-in r [:run :high-risk])))
        (is (some #(re-find #"wide keywords: 1 .*:k/conn \(2 files\)" %) (get-in r [:run :recall-frontier])))))
    (testing "a declared plumbing keyword is reported as HIGH RISK and its readers are not named"
      (let [r (run #{:k/conn})]
        (is (= 1 (get-in r [:run :named-count])))
        (is (= [{:keyword :k/conn :declared? true :at ['app/a] :hop 0 :readers 2 :reader-files 2}]
               (get-in r [:run :high-risk])))
        (is (true? (get-in r [:keywords :k/conn :high-risk])))
        (is (some #(re-find #"HIGH RISK: 1 plumbing.*:k/conn at app/a \(read by 2 var\(s\) in 2 file\(s\)\)" %)
                  (get-in r [:run :recall-frontier])))
        (is (not-any? #(re-find #"wide keywords" %) (get-in r [:run :recall-frontier])))))))

(deftest hub-threshold-treats-widely-read-keywords-as-high-risk
  (let [profiles {'app/a {:file "a.clj" :outputs #{:k/a :k/wide} :writer? true :write-path? true}
                  'app/r {:file "r.clj"}
                  'app/h1 {:file "h1.clj"}
                  'app/h2 {:file "h2.clj"}}
        run      (fn [threshold]
                   (blast/blast-radius
                    {:changed         [{:sym 'app/a :file "a.clj" :status :modified}]
                     :call-graph      (call-graph)
                     :attribute-graph (readers {:k/a ['app/r] :k/wide ['app/h1 'app/h2]})
                     :io-profiles     profiles
                     :dictionary      {}
                     :hub-threshold   threshold}))]
    (is (= 3 (get-in (run nil) [:run :named-count])))
    (let [r (run 2)]
      (is (= 1 (get-in r [:run :named-count])))
      (is (= [{:keyword :k/wide :declared? false :at ['app/a] :hop 0 :readers 2 :reader-files 2}]
             (get-in r [:run :high-risk])))
      (is (some #(re-find #"hub by reader count" %) (get-in r [:run :recall-frontier]))))))

(deftest presentation-namespaces-consume-but-do-not-supply
  (let [cg       (call-graph ['app.ui/screen 'app/save!])
        profiles {'app/save!   {:file "s.clj" :outputs #{:k/a} :writes #{:k/a} :writer? true :write-path? true}
                  'app.ui/screen {:file "u.cljc" :outputs #{:k/x} :declared-outputs #{:k/x} :writer? true}
                  'app/r1      {:file "r1.clj"}
                  'app/r2      {:file "r2.clj"}}
        run      (fn [prefixes]
                   (blast/blast-radius
                    {:changed         [{:sym 'app/save! :file "s.clj" :status :modified}]
                     :call-graph      cg
                     :attribute-graph (readers {:k/a ['app/r1] :k/x ['app/r2]})
                     :io-profiles     profiles
                     :dictionary      {}
                     :presentation-prefixes prefixes}))
        targets  #(set (map :target-sym (mapcat :affects (:candidates %))))]
    (is (= #{'app.ui/screen 'app/r1 'app/r2} (targets (run nil))))
    (let [r (run ["app.ui."])]
      (is (= #{'app.ui/screen 'app/r1} (targets r)))
      (is (some #(re-find #"presentation namespaces .*1 reached var" %) (get-in r [:run :recall-frontier]))))))

(deftest call-edges-respect-platform-and-boundaries
  (let [named   (fn [r] (set (map :target-sym (mapcat :affects (:candidates r)))))
        run     (fn [cg profiles seed]
                  (blast/blast-radius {:changed [{:sym seed :file (get-in profiles [seed :file]) :status :modified}]
                                       :call-graph cg :attribute-graph {} :io-profiles profiles :dictionary {}}))]
    (testing "platform: a JVM-only change does not make browser code stale through a .cljc var"
      (let [cg       (assoc (call-graph ['app.m/mut 'app/srv] ['app.ui/btn 'app.m/mut])
                            :edge-langs {['app.m/mut 'app/srv] #{:clj} ['app.ui/btn 'app.m/mut] #{:cljs}})
            profiles {'app/srv {:file "srv.clj"} 'app.m/mut {:file "m.cljc"} 'app.ui/btn {:file "btn.cljs"}}
            r        (run cg profiles 'app/srv)]
        (is (= #{'app.m/mut} (named r)))
        (is (= {:platform 1} (get-in r [:run :boundary-cuts])))
        (is (= #{'app.ui/btn} (named (run cg profiles 'app.m/mut)))
            "a change to the .cljc var itself reaches its browser caller")))
    (testing "reference: a component named but not invoked carries only its own change"
      (let [cg       (assoc (call-graph ['app.ui/Screen 'app/helper] ['app.ui/nav! 'app.ui/Screen])
                            :edge-langs {['app.ui/Screen 'app/helper] #{:cljs} ['app.ui/nav! 'app.ui/Screen] #{}}
                            :boundary {['app.ui/nav! 'app.ui/Screen] :reference})
            profiles {'app/helper {:file "h.cljc"} 'app.ui/Screen {:file "s.cljs"} 'app.ui/nav! {:file "n.cljs"}}]
        (is (= #{'app.ui/Screen} (named (run cg profiles 'app/helper))))
        (is (= #{'app.ui/nav!} (named (run cg profiles 'app.ui/Screen))))))
    (testing "dispatch: a transitive change in one implementation does not reach the protocol's callers"
      (let [cg       (assoc (call-graph ['app/Impl 'app/helper] ['app.p/method 'app/Impl] ['app/use 'app.p/method])
                            :edge-langs {} :dispatch-pairs #{['app.p/method 'app/Impl]})
            profiles {'app/helper {:file "h.clj"} 'app/Impl {:file "i.clj"} 'app.p/method {:file "p.clj"} 'app/use {:file "u.clj"}}
            r        (run cg profiles 'app/helper)]
        (is (= #{'app/Impl} (named r)))
        (is (= {:dispatch 1} (get-in r [:run :boundary-cuts])))
        (is (some #(re-find #"boundaries: 1 call edge" %) (get-in r [:run :recall-frontier])))
        (is (= #{'app.p/method 'app/use} (named (run cg profiles 'app/Impl)))
            "a change to the implementation itself reaches the dispatcher and its callers")))))

(deftest seed-does-not-supply-the-identity-its-writer-addresses
  (let [cg       (call-graph ['app/job 'app/save!])
        profiles {'app/job   {:file "j.clj"}
                  'app/save! {:file "s.clj" :outputs #{:company/id :ep/total} :writer? true :write-path? true}
                  'app/r-id  {:file "a.clj"}
                  'app/r-tot {:file "b.clj"}}
        r        (blast/blast-radius
                  {:changed [{:sym 'app/job :file "j.clj" :status :modified}]
                   :call-graph cg
                   :attribute-graph (readers {:company/id ['app/r-id] :ep/total ['app/r-tot]})
                   :io-profiles profiles
                   :dictionary {:keywords {:company/id {:class :ownership}}}})
        named    (set (map :target-sym (mapcat :affects (:candidates r))))]
    (is (contains? named 'app/r-tot) "what the writer stores for the seed reaches its readers")
    (is (not (contains? named 'app/r-id)) "the tenant key the writer addresses with does not")))

(deftest seed-coupled-through-a-resolver-supplies-what-it-declares
  (let [cg       (call-graph ['app/resolver 'app/helper])
        profiles {'app/helper   {:file "h.clj" :outputs #{:party/id-number :lookup/result}}
                  'app/resolver {:file "r.clj" :declared-outputs #{:lookup/result}}
                  'app/r-party  {:file "a.clj"} 'app/r-result {:file "b.clj"}}
        r        (blast/blast-radius
                  {:changed [{:sym 'app/helper :file "h.clj" :status :modified}]
                   :call-graph cg
                   :attribute-graph (readers {:party/id-number ['app/r-party] :lookup/result ['app/r-result]})
                   :io-profiles profiles :dictionary {}})
        named    (set (map :target-sym (mapcat :affects (:candidates r))))]
    (is (contains? named 'app/r-result))
    (is (not (contains? named 'app/r-party))
        "the helper's other keys go into an argument, not the resolver's output")))

(deftest sinks-and-browser-code-do-not-re-derive-supply
  (let [ag       (readers {:k/a ['app/facade 'app.ui/form] :k/b ['app/r-b] :k/c ['app/r-c]
                           :state.app.ui/draft ['app.ui/r-draft]})
        profiles {'app/seed     {:file "s.clj" :outputs #{:k/a} :writes #{:k/a} :writer? true :write-path? true}
                  'app/facade   {:file "f.clj" :writes #{:k/b} :writer? true :write-path? true}
                  'app.ui/form  {:file "form.cljs" :writes #{:k/c :state.app.ui/draft} :writer? true :write-path? true}
                  'app/r-b {:file "b.clj"} 'app/r-c {:file "c.clj"} 'app.ui/r-draft {:file "d.cljs"}}
        r        (blast/blast-radius {:changed [{:sym 'app/seed :file "s.clj" :status :modified}]
                                      :call-graph (call-graph) :attribute-graph ag :io-profiles profiles
                                      :dictionary {} :sink-vars #{'app/facade}})
        named    (set (map :target-sym (mapcat :affects (:candidates r))))]
    (is (contains? named 'app/facade) "the sink is named as a reader")
    (is (not (contains? named 'app/r-b)) "but does not re-derive what its callers hand it")
    (is (not (contains? named 'app/r-c)) "browser code persists no domain key")
    (is (contains? named 'app.ui/r-draft) "its client state still couples")))

(deftest egress-and-counter-writers-persist-no-domain-keys
  (let [cg       (call-graph ['app/job 'app/notify!] ['app/job 'app/next-number!])
        profiles {'app/job          {:file "j.clj"}
                  'app/notify!      {:file "n.clj" :writer? true :egress-only? true :outputs #{:invoice/number}}
                  'app/next-number! {:file "c.clj" :writer? true :state-only-writer? true
                                     :outputs #{:numbering/prefix :state.app/seq} :state-writes #{:state.app/seq}}
                  'app/r-num {:file "a.clj"} 'app/r-prefix {:file "b.clj"} 'app/r-seq {:file "d.clj"}}
        r        (blast/blast-radius
                  {:changed [{:sym 'app/job :file "j.clj" :status :modified}]
                   :call-graph cg
                   :attribute-graph (readers {:invoice/number ['app/r-num] :numbering/prefix ['app/r-prefix]
                                              :state.app/seq ['app/r-seq]})
                   :io-profiles profiles :dictionary {}})
        named    (set (map :target-sym (mapcat :affects (:candidates r))))]
    (is (= #{'app/r-seq} named)
        "a Slack post comes back to no reader; a counter atom stores only its own state")))

(deftest browser-code-passes-down-client-state
  (let [cg       (assoc (call-graph ['app.ui/control 'app.ui/grow!])
                        :edge-langs {['app.ui/control 'app.ui/grow!] #{:cljs}})
        profiles {'app.ui/control {:file "c.cljs"}
                  'app.ui/grow!   {:file "p.cljs" :writer? true :state-only-writer? true
                                   :outputs #{:state.app.ui/grown} :state-writes #{:state.app.ui/grown}}
                  'app.ui/ungrow! {:file "p.cljs"}}
        r        (blast/blast-radius
                  {:changed [{:sym 'app.ui/control :file "c.cljs" :status :modified}]
                   :call-graph cg :attribute-graph (readers {:state.app.ui/grown ['app.ui/ungrow!]})
                   :io-profiles profiles :dictionary {}})]
    (is (contains? (set (map :target-sym (mapcat :affects (:candidates r)))) 'app.ui/ungrow!)
        "a browser atom couples the code that sets it to the code that reads it")))

(deftest framework-envelope-and-dynamic-context-are-not-passed-down
  (let [cg       (call-graph ['app/job 'app/save!])
        profiles {'app/job   {:file "j.clj"}
                  'app/save! {:file "s.clj" :writer? true :write-path? true
                              :outputs #{:ep/total :com.lib.form/delta :state.app.ctx/*request*}}
                  'app/r-tot {:file "a.clj"} 'app/r-env {:file "b.clj"} 'app/r-ctx {:file "c.clj"}}
        r        (blast/blast-radius
                  {:changed [{:sym 'app/job :file "j.clj" :status :modified}]
                   :call-graph cg
                   :attribute-graph (readers {:ep/total ['app/r-tot] :com.lib.form/delta ['app/r-env]
                                              :state.app.ctx/*request* ['app/r-ctx]})
                   :io-profiles profiles :dictionary {}
                   :library-namespaces #{"com.lib.form"}})
        named    (set (map :target-sym (mapcat :affects (:candidates r))))]
    (is (= #{'app/r-tot} named)
        "a library's envelope key and the context the writer binds are not what the job hands it")))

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
