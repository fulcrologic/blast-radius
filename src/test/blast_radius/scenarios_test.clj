(ns blast-radius.scenarios-test
  "End-to-end recall scenarios (design §15.10 — 'seed known data-coupled pairs and confirm they
   appear in the candidate set'). Each scenario copies the `fixtures/shop` app into a throwaway
   git repo, commits one small change on top of `base`, runs the real pipeline (`cli/run`,
   native `clj-kondo`), and asserts WHICH vars the change names and through WHICH keyword.

   The fixture is the canonical shape from design §2: a writer (`shop.invoice/save!`, WRITE sink
   only) persists `:invoice/total`; unrelated code reads it (`shop.report`), re-derives a cached
   attribute from it (`shop.analytics` -> `:doc.analytics/total`) which accounting reads; a
   Pathom resolver sources `:invoice/summary` for a CLJS component across the wire.

   Requires `git` and the native `clj-kondo` binary on PATH (as the tool itself does)."
  (:require
   [blast-radius.cli :as cli]
   [blast-radius.evaluate :as evaluate]
   [blast-radius.review :as review]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(def ^:private ^:dynamic *repo* nil)

(defn- sh!
  "Runs `args` in `dir`, throwing with stderr on a non-zero exit."
  [dir & args]
  (let [{:keys [exit out err]} (apply shell/sh (concat args [:dir (str dir)]))]
    (when-not (zero? exit)
      (throw (ex-info (str "command failed: " (str/join " " args)) {:exit exit :err err})))
    out))

(defn- copy-tree!
  "Copies directory `from` (recursively) into directory `to`."
  [from to]
  (doseq [f (file-seq (io/file from))
          :when (.isFile f)]
    (let [rel    (str (.relativize (.toPath (io/file from)) (.toPath f)))
          target (io/file to rel)]
      (io/make-parents target)
      (io/copy f target))))

(defn- with-fixture-repo
  "`use-fixtures :once` — materializes the fixture app as a git repo with a `base` tag."
  [f]
  (let [dir (str (Files/createTempDirectory "blast-radius-fixture" (make-array FileAttribute 0)))]
    (copy-tree! (io/file (io/resource "fixtures/shop")) dir)
    (spit (io/file dir ".blast-radius.edn") (pr-str {:ns-prefixes ["shop."] :paths ["src/main"]}))
    (sh! dir "git" "init" "-q" "-b" "main" ".")
    (sh! dir "git" "config" "user.email" "test@example.com")
    (sh! dir "git" "config" "user.name" "test")
    (sh! dir "git" "add" "-A")
    (sh! dir "git" "commit" "-q" "-m" "base")
    (sh! dir "git" "tag" "base")
    (binding [*repo* dir]
      (f))))

(use-fixtures :once with-fixture-repo)

(defn- commit!
  "Commits `edits` (`[[repo-relative-file old-text new-text] …]`) on a fresh branch `label` off
   `base`."
  [label edits]
  (sh! *repo* "git" "checkout" "-q" "-B" label "base")
  (doseq [[file old new] edits]
    (let [f   (io/file *repo* file)
          src (slurp f)]
      (assert (str/includes? src old) (str "fixture edit does not apply: " old))
      (spit f (str/replace src old new))))
  (sh! *repo* "git" "commit" "-q" "-am" label))

(defn- radius
  "Commits `edits` (`[[repo-relative-file old-text new-text] …]`) on a fresh branch `label` off
   `base`, runs the pipeline for `base..label`, and returns the parsed `blast-radius.edn`."
  [label edits & [opts]]
  (commit! label edits)
  (let [out (str (io/file *repo* ".blast-radius" (str label ".edn")))]
    (io/make-parents out)
    (with-out-str
      (cli/run (merge {:repo-root *repo* :ref-a "base" :ref-b label :out-file out} opts)))
    (edn/read-string (slurp out))))

(defn- named
  "Returns `{target-sym via-keywords}` for every coupling the run named."
  [result]
  (into {} (for [c (:candidates result), a (:affects c)] [(:target-sym a) (:via-keywords a)])))

(def ^:private invoice "src/main/shop/invoice.clj")
(def ^:private resolvers "src/main/shop/resolvers.clj")

(deftest changed-writer-names-readers-across-time
  (testing "editing the function that WRITES :invoice/total (a write sink only, no read sink)"
    (let [result (radius "writer-body"
                         [[invoice
                           ":invoice/total (calc-total (:invoice/items inv))"
                           ":invoice/total (inc (calc-total (:invoice/items inv)))"]])
          n      (named result)]
      (is (= #{:invoice/total} (n 'shop.report/aging-report)) "an unrelated reader of the persisted attribute")
      (is (= #{:invoice/total} (n 'shop.analytics/add-analytics!)))
      (testing "and the derived-data cascade continues to readers of the re-derived attribute"
        (is (= #{:doc.analytics/total} (n 'shop.accounting/ledger-lines)))
        (is (= {1 2, 2 1} (get-in result [:run :named-by-hop]))))
      (is (not (contains? n 'shop.unrelated/greet))))))

(deftest changed-helper-of-a-writer-names-the-writers-readers
  (testing "editing a PURE helper whose caller persists the value it computes"
    (let [n (named (radius "writer-helper"
                           [[invoice "(reduce + 0 (map :item/amount items))" "(reduce + 1 (map :item/amount items))"]]))]
      (is (= #{} (n 'shop.invoice/save!)) "the caller is stale by the call edge")
      (is (= #{:invoice/total} (n 'shop.report/aging-report)))
      (is (= #{:doc.analytics/total} (n 'shop.accounting/ledger-lines))))))

(deftest changed-tx-builder-supplies-what-it-constructs
  (testing "editing a builder that RETURNS tx-data to the writer supplies the keys it constructs"
    (let [result (radius "tx-builder" [[invoice ":invoice/status :open}" ":invoice/status :draft}"]])]
      (is (contains? (get (named result) 'shop.report/aging-report) :invoice/status))
      (is (= #{'shop.invoice/invoice-tx} (get-in result [:keywords :invoice/status :producers]))))))

(deftest changed-resolver-helper-crosses-the-wire
  (testing "editing a pure helper of a Pathom resolver names the CLJS readers of the resolver's output"
    (let [result  (radius "resolver-helper" [["src/main/shop/helpers.clj" "Invoice total: " "Total: "]])
          n       (named result)
          ui-file (first (filter #(= "src/main/shop/ui.cljs" (:file %)) (:candidates result)))]
      (is (= #{:invoice/summary} (n 'shop.ui/InvoiceCard)))
      (is (not (contains? n 'shop.ui/BadgeChip)) "a component reading a different resolver's output is not named")
      (is (= ['shop.helpers/summarize] (mapv :sym (:change ui-file))) "the candidate names the originating change"))))

(deftest deleted-or-narrowed-producer-names-its-readers
  (let [badge-resolver (str "(pco/defresolver invoice-badge [env {:invoice/keys [id]}]\n"
                            "  {::pco/input  [:invoice/id]\n"
                            "   ::pco/output [:invoice/badge]}\n"
                            "  {:invoice/badge (str \"#\" id)})\n")]
    (testing "DELETING a resolver perturbs the supply of its output (§10 supply-side symmetry)"
      (let [result (radius "resolver-deleted" [[resolvers badge-resolver ""]])]
        (is (= {'shop.ui/BadgeChip #{:invoice/badge}} (named result)))
        (is (= :disappeared (get-in result [:keywords :invoice/badge :delta])))
        (is (= :removes (-> result :candidates first :affects first :rank-why :delta-role)))))
    (testing "a SURVIVING resolver that stops producing a key does too"
      (let [result (radius "output-removed"
                           [[resolvers "::pco/output [:invoice/badge]}" "::pco/output []}"]
                            [resolvers "{:invoice/badge (str \"#\" id)})" "{})"]])]
        (is (= {'shop.ui/BadgeChip #{:invoice/badge}} (named result)))))
    (testing "with the :old-side-supply rule off, the deletion names nothing"
      (is (empty? (named (radius "resolver-deleted-no-old-side" [[resolvers badge-resolver ""]]
                                 {:rules #{:write-path-supply :stale-producers}})))))))

(deftest changed-pure-reader-has-no-data-blast
  (testing "editing a function that only READS (calls a :source? read sink) seeds no data edge"
    (let [result (radius "pure-reader"
                         [["src/main/shop/report.clj" "(str (:invoice/total inv))" "(str \"$\" (:invoice/total inv))"]])]
      (is (empty? (named result)))
      (is (false? (-> result :changes first :write-coupled?)))
      (is (some #(str/starts-with? % "pure-reader prune: 1 changed var(s)") (get-in result [:run :recall-frontier]))
          "the prune is disclosed on the recall frontier, never silent"))))

(deftest query-position-keywords-are-not-supply
  (let [audit    "src/main/shop/audit.clj"
        no-f6    {:fixes #{:f1 :f2 :f3 :f4 :f5}}
        body     [[audit "(:invoice/notes inv)" "(str (:invoice/notes inv))"]]
        pattern  [[audit "[:invoice/notes {:invoice/lines [:line/qty]}]" "[:invoice/notes {:invoice/lines [:line/qty :line/id]}]"]]]
    (testing "a writer supplies what it CONSTRUCTS, not the attributes its pull pattern asks for (fix :f6)"
      (let [n (named (radius "pull-pattern" body))]
        (is (= #{'shop.stock/audit-rows} (set (keys n))))
        (is (= #{:audit/note :audit/lines} (n 'shop.stock/audit-rows)))))
    (testing "with :f6 ablated the pattern's keywords count as production again"
      (is (contains? (named (radius "pull-pattern-no-f6" body no-f6)) 'shop.stock/notes-report)))
    (testing "a changed `def` holding a pull pattern makes its caller stale but supplies nothing itself"
      (let [n (named (radius "pattern-var" pattern))]
        (is (= #{} (n 'shop.audit/audit-log!)))
        (is (contains? n 'shop.stock/audit-rows))
        (is (not (contains? n 'shop.stock/notes-report)))))
    (testing "ablated, the pattern var supplies every keyword it lists"
      (is (contains? (named (radius "pattern-var-no-f6" pattern no-f6)) 'shop.stock/notes-report)))))

(deftest reader-callers-rule-continues-past-a-reader
  (let [edit [[invoice ":invoice/status :open}" ":invoice/status :draft}"]]]
    (testing "by default the caller of a data-reached reader is not expanded, and that is disclosed"
      (let [result (radius "reader-callers-off" edit)
            n      (named result)]
        (is (= #{:invoice/status} (n 'shop.export/status-of)))
        (is (not (contains? n 'shop.export/export-status!)))
        (is (some #(str/starts-with? % "bounded closure:") (get-in result [:run :recall-frontier])))))
    (testing "with :reader-callers the caller is stale, and what it persists cascades (formal-model RA)"
      (let [result  (radius "reader-callers-on" edit {:extra-rules #{:reader-callers}})
            n       (named result)
            affects (into {} (for [c (:candidates result), a (:affects c)] [(:target-sym a) a]))]
        (is (= #{} (n 'shop.export/export-status!)))
        (is (= #{'shop.export/status-of} (:stale-via (affects 'shop.export/export-status!))))
        (is (= #{:export/status} (n 'shop.stock/export-size)))
        (is (= [1 2 3] (mapv (comp :hop affects)
                             ['shop.export/status-of 'shop.export/export-status! 'shop.stock/export-size])))
        (is (some #(str/starts-with? % "rule :reader-callers ON: 1 caller(s)") (get-in result [:run :recall-frontier])))))))

(deftest wire-writes-rule-makes-client-params-supply
  (let [edit [["src/main/shop/ui.cljs" ":discount/amount amount}" ":discount/amount (inc amount)}"]]]
    (testing "by default a client `transact!` is not a write sink; the gap is on the frontier"
      (let [result (radius "wire-off" edit)]
        (is (empty? (named result)))
        (is (some #(str/starts-with? % "client->server params: 2 wire sink(s)") (get-in result [:run :recall-frontier])))))
    (testing "with :wire-writes the server code reading the params is named"
      (let [n (named (radius "wire-on" edit {:extra-rules #{:wire-writes}}))]
        (is (= #{:discount/amount} (n 'shop.server/apply-discount)))))))

(deftest review-plan-gates-fan-out-on-verdicts
  (let [result (radius "review-plan" [[invoice ":invoice/status :open}" ":invoice/status :draft}"]]
                       {:extra-rules #{:reader-callers}})
        syms   (fn [plan k] (set (map #(if (map? %) (:target-sym %) %) (get plan k))))]
    (testing "first ask about what is directly coupled to the change"
      (let [plan (review/plan result)]
        (is (contains? (syms plan :next) 'shop.export/status-of))
        (is (every? #(= 1 (:hop %)) (:next plan)))
        (is (contains? (syms plan :pending) 'shop.stock/export-size))))
    (testing "a reader judged :clear makes everything named only through it skippable"
      (let [plan (review/plan result {'shop.export/status-of :clear})]
        (is (= #{'shop.export/export-status! 'shop.stock/export-size} (syms plan :pruned)))))
    (testing "the CLI subcommand reads the result and verdict files"
      (let [out      (str (io/file *repo* ".blast-radius" "review-plan.edn"))
            verdicts (str (io/file *repo* ".blast-radius" "verdicts.edn"))]
        (spit verdicts (pr-str {'shop.export/status-of :affected}))
        (let [printed (with-out-str (cli/review-command [out "--verdicts" verdicts "--batch" "50"]))
              plan    (edn/read-string printed)]
          (is (contains? (syms plan :next) 'shop.export/export-status!))
          (is (= 1 (get-in plan [:counts :affected]))))))))

(deftest project-io-facade-is-a-sink-through-ns-aliases
  (let [edit    [["src/main/shop/notes.clj" "(str s))" "(str s \"!\"))"]]
        no-pass {:rules #{:write-path-supply :stale-producers :old-side-supply :state-supply}}]
    (testing "without pass-down an unregistered facade hides the write: the stale caller is not a known writer"
      (let [n (named (radius "facade-unregistered" edit no-pass))]
        (is (= #{} (n 'shop.notes/add-note!)))
        (is (not (contains? n 'shop.stock/note-size)))))
    (testing ":sink-ns-aliases maps the facade namespace onto the library it re-exports"
      (let [n (named (radius "facade-aliased" edit (assoc no-pass :sink-ns-aliases '{shop.db datomic.api})))]
        (is (= #{:note/text} (n 'shop.stock/note-size)))))
    (testing "rule :pass-down-supply needs no configuration: the stale caller hands what it builds to a writer"
      (let [result (radius "facade-pass-down" edit)]
        (is (= #{:note/text} ((named result) 'shop.stock/note-size)))
        (is (= '#{shop.notes/add-note!} (get-in result [:keywords :note/text :producers])))))))

(deftest project-declaration-macro-is-read-by-kind
  (let [edit [["src/main/shop/queries.clj" "{:invoice/age 3})" "{:invoice/age 4})"]]]
    (testing "an unknown wrapper macro declares nothing"
      (is (not (contains? (named (radius "wrapper-macro-unknown" edit)) 'shop.ui/AgeChip))))
    (testing ":declaration-macros reads it as a resolver, across the wire"
      (let [result (radius "wrapper-macro-declared" edit
                           {:declaration-macros '{shop.pathom/defquery :resolver}})]
        (is (= #{:invoice/age} ((named result) 'shop.ui/AgeChip)))
        (is (= #{'shop.queries/invoice-age} (get-in result [:keywords :invoice/age :producers])))))))

(deftest co-change-recall-from-history
  (commit! "co-change"
           [[invoice
             ":invoice/total (calc-total (:invoice/items inv))"
             ":invoice/total (inc (calc-total (:invoice/items inv)))"]
            ["src/main/shop/report.clj" "(str (:invoice/total inv))" "(str \"$\" (:invoice/total inv))"]
            ["src/main/shop/unrelated.clj" "(str \"hi \" n)" "(str \"hello \" n)"]])
  (let [result (evaluate/evaluate {:repo-root *repo* :rev "co-change" :commits 5})
        trials (into {} (map (juxt :seed-file identity)) (-> result :commits first :trials))]
    (testing "each changed file is seeded ALONE and asked for the other files of its commit"
      (is (= 3 (count trials)))
      (is (= #{"src/main/shop/report.clj"} (:hit (trials invoice))) "the writer names its reader")
      (is (= #{"src/main/shop/unrelated.clj"} (:missed (trials invoice))))
      (is (empty? (:hit (trials "src/main/shop/report.clj"))) "a reader does not name its writer"))
    (testing "directed recall counts both directions; pair recall credits a pair named from either side"
      (is (= {:pairs 6 :hit 1 :recall 0.167} (get-in result [:summary :directed])))
      (is (= {:pairs 3 :hit 1 :recall 0.333} (get-in result [:summary :pairs])))
      (is (= 1 (get-in result [:summary :commits]))))
    (testing "the cost side: how much each single-file radius names"
      (is (pos? (get-in result [:summary :named-files :max])))
      (is (<= 0 (get-in result [:summary :radius-fraction :mean]) 1)))
    (testing "a sweeping commit is skipped, with the reason"
      (let [skipped (evaluate/evaluate {:repo-root *repo* :rev "co-change" :commits 1 :max-files 2})]
        (is (re-find #"3 files changed" (-> skipped :commits first :skipped)))
        (is (zero? (get-in skipped [:summary :commits])))))))
