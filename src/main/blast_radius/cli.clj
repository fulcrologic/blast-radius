(ns blast-radius.cli
  "Runnable entry point for Blast Radius — the 'reliably runnable against dataico'
   deliverable (design §23). Wires the verified components (analysis, call-graph,
   keyword-index, io + declaration plugins, dictionary, changed, attribute-graph,
   infer, blast) into one idempotent pipeline that writes `blast-radius.edn` and
   prints the §23 recall frontier plus the affected-file count to stdout.

   PUBLIC:
     * `run`   — programmatic entry; returns the path to the written EDN.
     * `-main` — CLI entry; parses argv into the `run` option map."
  (:require
   [blast-radius.analysis :as analysis]
   [blast-radius.attribute-graph :as ag]
   [blast-radius.blast :as blast]
   [blast-radius.call-graph :as cg]
   [blast-radius.changed :as changed]
   [blast-radius.dictionary :as dict]
   [blast-radius.forms :as forms]
   [blast-radius.infer :as infer]
   [blast-radius.io :as bio]
   [blast-radius.keyword-index :as ki]
   [blast-radius.plugins :as plugins]
   [blast-radius.plugins.rad-resolvers :as rr]
   [blast-radius.review :as review]
   [blast-radius.slice :as slice]
   [clojure.edn :as edn]
   [clojure.java.io :as jio]
   [clojure.java.shell :as shell]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [rewrite-clj.zip :as z]))

(defn- absolute-path
  "Returns the absolute path string for a clj-kondo (relative) `filename`, resolved
   against `src-root` when not already absolute."
  [src-root filename]
  (let [f (jio/file filename)]
    (if (.isAbsolute f) (.getPath f) (.getPath (jio/file src-root filename)))))

(defn- sink-coupling-by-caller
  "Returns `{caller-sym {:read? :write? :source? :sinks [fq-sym …]}}` — the DIRECT
   sink coupling of every caller, computed in a SINGLE pass over `call-usages`
   (the §17 `var-io-from-usages` coupling, batched so the full 400k+ usage list is
   not rescanned per var, design §12/§27.2 performance). `sinks` is the registry.

   The caller symbol is `(symbol from from-var)` (var-level), matching the call-graph
   node identity; the matched callee is the normalized resolved `:to` symbol."
  [call-usages sinks]
  (persistent!
   (reduce
    (fn [acc {:keys [from from-var to]}]
      (if-let [sink (and from-var (get sinks to))]
        (let [caller (symbol (str from) (str from-var))
              cur    (get acc caller {:read? false :write? false :source? false :sinks #{}})
              ios    (:io sink)]
          (assoc! acc caller
                  {:read?   (or (:read? cur) (contains? ios :read))
                   :write?  (or (:write? cur) (contains? ios :write))
                   :source? (or (:source? cur) (boolean (:source? sink)))
                   :sinks   (conj (:sinks cur) to)}))
        acc))
    (transient {})
    call-usages)))

(defn- usage-caller
  "Returns the calling var symbol of call `usage`, or nil for a top-level usage."
  [{:keys [from from-var]}]
  (when (and from from-var) (symbol (str from) (str from-var))))

(defn- written-syms
  "Returns the symbols call `usage`'s callee may be WRITTEN as at the call site: through its
   alias (`d/pull`), bare (referred) or fully qualified. clj-kondo records the alias but not
   the literal text, so an un-aliased usage yields both remaining spellings."
  [{:keys [alias to-ns callee]}]
  (if alias
    [(symbol (str alias) (str callee))]
    [(symbol (str callee)) (symbol (str to-ns) (str callee))]))

(defn- pattern-context
  "Returns `{caller {:heads {written-sym arg-index} :refs {written-sym target-var}}}` for every
   var that calls a sink carrying `:pattern-arg`: `:heads` is what `bio/classify-roles` needs
   to find the pattern argument syntactically, `:refs` resolves a SYMBOL found there to the
   var it names (a `def`-held pull pattern)."
  [call-usages sinks]
  (let [heads (reduce
               (fn [acc {:keys [to] :as u}]
                 (let [n      (:pattern-arg (get sinks to))
                       caller (usage-caller u)]
                   (if (and n caller)
                     (reduce #(assoc-in %1 [caller :heads %2] n) acc (written-syms u))
                     acc)))
               {}
               call-usages)]
    (if (empty? heads)
      heads
      (reduce
       (fn [acc {:keys [to-ns callee] :as u}]
         (let [caller (usage-caller u)]
           (if (contains? acc caller)
             (reduce #(assoc-in %1 [caller :refs %2] (symbol (str to-ns) (str callee)))
                     acc (written-syms u))
             acc)))
       heads
       call-usages))))

(defn- effective-rules
  "Returns the role rules in force for run `opts`: `:rules` (default `blast/default-rules`)
   plus any `:extra-rules` (from `blast/optional-rules`)."
  [{:keys [rules extra-rules]}]
  (into (set (or rules blast/default-rules)) extra-rules))

(def default-definition-forms
  "Top-level forms `(head :some/key …)` that DEFINE something about the keyword they are
   given — the keyword is what the form produces, not something it reads. A changed spec
   names the users of its key; a changed writer of that key does not name the spec. Extend
   with `:definition-forms` in `.blast-radius.edn`."
  '#{clojure.spec.alpha/def cljs.spec.alpha/def})

(def default-void-fns
  "Functions and macros called only for their EFFECT — what they are handed goes nowhere
   (design §33). The dependence slice does not carry a changed value through a call of one,
   so a log line in tail position is not mistaken for a returned value. Extend with
   `:void-fns` in `.blast-radius.edn`."
  (into #{}
        (for [n '[clojure.tools.logging taoensso.timbre]
              l '[trace debug info warn error fatal report
                  tracef debugf infof warnf errorf fatalf reportf]]
          (symbol (str n) (str l)))))

(defn- io-options
  "Returns the `fast-symbol-io` opts implied by run `opts`: fix `:f6` (query-position keywords
   are reads), the project's `:component-macros`, `:state-mutators` and `:definition-forms`."
  [{:keys [fixes component-macros state-mutators definition-forms] :as opts}]
  (cond-> {:query-reads?  (contains? (or fixes blast/default-fixes) :f6)
           :state-supply? (contains? (effective-rules opts) :state-supply)
           :definition-forms (into default-definition-forms definition-forms)}
    (seq component-macros) (assoc :component-macros (into #{} (map name) component-macros))
    (seq state-mutators)   (assoc :state-mutators (into #{} (map name) state-mutators))))

(defn state-key
  "Returns the edge-(B) key standing for the mutable state held in var `sym`
   (`app.cache/store` -> `:state.app.cache/store`). Shared state couples its writers to its
   readers exactly as a persisted attribute does, so it travels the same data edge under a
   keyword that cannot collide with a domain attribute."
  [sym]
  (keyword (str "state." (namespace sym)) (name sym)))

(defn- stamp-state
  "Returns `profiles` with shared-state coupling added (rule `:state-supply`, design §32.2).
   `state-syms` is `{caller #{symbol-as-written}}` — what each var mutates or rebinds, from
   the classifier. Each such symbol is resolved through the caller's own var-usages; when it
   names a var of this project, that var is STATE: every var that mutates it writes
   `(state-key var)` (and is a writer, `:io :write?`), and every var that references it reads
   that key."
  [profiles state-syms call-usages]
  (if (empty? state-syms)
    profiles
    (let [target  (fn [{:keys [to-ns callee]}] (symbol (str to-ns) (str callee)))
          writes  (reduce (fn [acc u]
                            (let [caller (usage-caller u)
                                  want   (get state-syms caller)
                                  t      (target u)]
                              (if (and want (contains? profiles t) (some want (written-syms u)))
                                (update acc caller (fnil conj #{}) t)
                                acc)))
                          {} call-usages)
          state?  (into #{} (mapcat val) writes)
          ;; binding an earmuffed `*dynamic*` var gives it a value for the callees; it does not
          ;; read the value an unrelated binder set
          dynamic? (fn [v] (re-matches #"\*.+\*" (name v)))
          binds?   (fn [caller t] (and (dynamic? t) (contains? (get writes caller) t)))
          reads   (reduce (fn [acc u]
                            (let [caller (usage-caller u)
                                  t      (target u)]
                              (if (and caller (contains? state? t) (contains? profiles caller)
                                       (not (binds? caller t)))
                                (update acc caller (fnil conj #{}) (state-key t))
                                acc)))
                          {} call-usages)
          tag     (fn [p ks] (update p :provenance merge (zipmap ks (repeat #{:state}))))]
      (as-> profiles $
        (reduce-kv (fn [ps caller ks] (update ps caller #(-> % (update :reads into ks) (tag ks)))) $ reads)
        (reduce-kv (fn [ps caller vars]
                     (let [ks (into #{} (map state-key) vars)]
                       (update ps caller #(-> %
                                              (update :outputs into ks)
                                              (assoc :state-writes ks)
                                              ;; a writer ONLY of state stores no caller's map
                                              (cond-> (not (get-in % [:io :write?])) (assoc :state-only-writer? true))
                                              (assoc-in [:io :write?] true)
                                              (tag ks)))))
                   $ writes)))))

(defn- fast-symbol-io
  "Returns `{var-sym profile}` in the §17 shape `blast-radius.io/symbol-io` produces,
   but built for whole-repo scale: file source is read ONCE per file (vars sliced from
   a cached line vector) and sink coupling comes from the precomputed
   `coupling` index. Reuses the verified `bio/classify-roles` for role extraction.

   This is a performance specialization of `symbol-io` for the runnable CLI — it does
   not change `io.clj`'s semantics, only the iteration strategy (single-pass coupling +
   per-file read caching) so the pipeline completes against the full dataico tree.

   `opts`: `:query-reads?` (fix `:f6`, default true) and `:component-macros` are passed to
   `bio/classify-roles`. With `:query-reads?`, each var's calls to `:pattern-arg` sinks locate
   its pull/query patterns, and a `def` handed to one as a symbol is re-classified as a
   pattern-holding var (all of its keywords are reads)."
  ([normalized sinks src-root] (fast-symbol-io normalized sinks src-root {}))
  ([normalized sinks src-root {:keys [component-macros] :as opts}]
   (let [call-usages (:call-usages normalized)
         coupling    (sink-coupling-by-caller call-usages sinks)
         query-reads? (get opts :query-reads? true)
         patterns    (if query-reads? (pattern-context call-usages sinks) {})
         ;; Cache file -> line vector so each file is read exactly once.
         file->lines (volatile! {})
         lines-of    (fn [filename]
                       (or (get @file->lines filename)
                           (let [path (absolute-path src-root filename)
                                 ls   (try
                                        (with-open [r (jio/reader path)]
                                          (vec (line-seq r)))
                                        (catch Exception _ []))]
                             (vswap! file->lines assoc filename ls)
                             ls)))
         source-of   (fn [{:keys [filename row end-row]}]
                       (let [lines (lines-of filename)
                             end   (or end-row row)
                             slice (when (and row (seq lines))
                                     (subvec lines (min (dec row) (count lines))
                                             (min end (count lines))))]
                         (when (seq slice) (str/join "\n" slice))))
         ;; `::k` / `::alias/k` resolve through the var's namespace and its file's aliases.
         aliases     (reduce (fn [m {:keys [filename alias to]}]
                               (cond-> m (and alias to) (assoc-in [filename alias] to)))
                             {} (:namespace-usages normalized))
         roles-of    (fn [{:keys [sym ns filename] :as var-def} extra]
                       (if-let [src (source-of var-def)]
                         (bio/classify-roles src (merge {:query-reads?     query-reads?
                                                         :auto-resolve     (bio/auto-resolver ns (get aliases filename))
                                                         :component-macros component-macros
                                                         :state-mutators   (:state-mutators opts)
                                                         :pattern-heads    (get-in patterns [sym :heads])}
                                                        extra))
                         {:inputs #{} :outputs #{} :reads #{} :unparsed? true}))
         ;; a definition form `(s/def :k …)` DECLARES `:k`; it does not read it
         def-forms   (:definition-forms opts)
         defined-kw  (fn [{:keys [defined-by arg-strs ns filename]}]
                       (when (and (seq def-forms) (contains? def-forms defined-by) (first arg-strs))
                         (let [k (try (z/sexpr (z/of-string (first arg-strs)
                                                            {:auto-resolve (bio/auto-resolver ns (get aliases filename))}))
                                      (catch Exception _ nil))]
                           (when (qualified-keyword? k) k))))
         profile     (fn [{:keys [sym filename] :as var-def} roles]
                       (let [io* (get coupling sym {:read? false :write? false :source? false :sinks #{}})
                             kws (into (into (:inputs roles) (:outputs roles)) (:reads roles))
                             dk  (defined-kw var-def)]
                         (cond-> {:sym        sym
                                  :file       filename
                                  :inputs     (:inputs roles)
                                  :outputs    (cond-> (:outputs roles) dk (disj dk))
                                  :reads      (cond-> (:reads roles) dk (disj dk))
                                  :writes     #{}
                                  :io         {:read? (:read? io*) :write? (:write? io*) :sinks (vec (:sinks io*))}
                                  :source?    (:source? io*)
                                  :provenance (zipmap kws (repeat #{:syntactic}))}
                           dk                (assoc :declared-outputs #{dk} :defines-keyword dk)
                           (:unparsed? roles) (assoc :unparsed? true))))
         pattern-vars (volatile! #{})
         state-syms   (volatile! {})
         profiles    (persistent!
                      (reduce
                       (fn [acc {:keys [sym] :as var-def}]
                         (let [roles (roles-of var-def nil)]
                           (when-let [syms (seq (:pattern-syms roles))]
                             (vswap! pattern-vars into (keep (get-in patterns [sym :refs] {})) syms))
                           (when (seq (:state-syms roles))
                             (vswap! state-syms assoc sym (:state-syms roles)))
                           (assoc! acc sym (profile var-def roles))))
                       (transient {})
                       (:vars normalized)))]
     ;; second pass: a `def` used as a sink's pattern holds a pattern, not data
     (cond-> (if (empty? @pattern-vars)
               profiles
               (reduce
                (fn [acc {:keys [sym] :as var-def}]
                  (if (contains? @pattern-vars sym)
                    (assoc acc sym (assoc (profile var-def (roles-of var-def {:pattern-var? true}))
                                          :pattern-var? true))
                    acc))
                profiles
                (:vars normalized)))
       ;; shared mutable state: its mutators write it, everything referencing it reads it
       (get opts :state-supply? true) (stamp-state @state-syms call-usages)))))

(defn- unparsed-backstop
  "Returns `{kw #{var}}` — the keyword-index reader backstop (§28), applied only where the
   positional classifier could not read a var's source (`:unparsed?` profiles: a var defined
   inside another form, two forms on one row, a reader error). Every qualified keyword
   clj-kondo saw inside such a var's row range is a READ of that var: we cannot tell its role,
   so the var is named whenever the keyword is perturbed, and never credited with supplying it."
  [normalized io-profiles]
  (let [unparsed (into [] (filter #(:unparsed? (get io-profiles (:sym %)))) (:vars normalized))
        by-file  (group-by :filename unparsed)]
    (if (empty? unparsed)
      {}
      (reduce (fn [m {:keys [kw filename row]}]
                (reduce (fn [m {r :row e :end-row sym :sym}]
                          (if (and r row (<= r row (or e r)))
                            (update m kw (fnil conj #{}) sym)
                            m))
                        m (get by-file filename)))
              {} (ki/qualified-keyword-rows normalized)))))

(defn- var-indexer
  "Returns a memoized `(fn [sym])` -> the slicer index (`slice/index-form`) of var `sym`'s
   form, re-read from `src-root` by its analysis row range, or nil when it cannot be read."
  [normalized src-root]
  (let [var-def  (into {} (map (juxt :sym identity)) (:vars normalized))
        aliases  (reduce (fn [m {:keys [filename alias to]}]
                           (cond-> m (and alias to) (assoc-in [filename alias] to)))
                         {} (:namespace-usages normalized))
        lines-of (memoize (fn [filename]
                            (try (with-open [r (jio/reader (absolute-path src-root filename))]
                                   (vec (line-seq r)))
                                 (catch Exception _ []))))]
    (memoize
     (fn [sym]
       (when-let [{:keys [ns filename row end-row]} (var-def sym)]
         (let [lines (lines-of filename)
               slice (when (and row (seq lines))
                       (subvec lines (min (dec row) (count lines)) (min (or end-row row) (count lines))))]
           (when (seq slice)
             (slice/index-form (str/join "\n" slice)
                               {:auto-resolve (bio/auto-resolver ns (get aliases filename))}))))))))

(defn- dependence-fn
  "Returns the per-var slicer `blast/value-reach` asks (design §33): `(fn [var cause])` ->
   `{:found? :keys :return :calls :literals}`, or nil when `var`'s form cannot be read or the
   perturbation cannot be located in it (the caller then assumes it flows everywhere).

   A var's form is re-read from `src-root` by its analysis row range and indexed once. The
   `cause` is turned into slice origins: for a `:modified` changed var the sub-forms that
   differ from its `:old-src` (an added var, or one changed at its root, is not sliced); for
   stale `:callees` every reference to a symbol of that name; for perturbed `:keywords` their
   read sites — a shared-state key `:state.<ns>/<var>` is a reference to `<var>`. The calls
   the slice reports are resolved, by name, to the var's project callees in `call-graph`."
  [{:keys [normalized src-root changed call-graph sinks opts]}]
  (let [var-def    (into {} (map (juxt :sym identity)) (:vars normalized))
        aliases    (reduce (fn [m {:keys [filename alias to]}]
                             (cond-> m (and alias to) (assoc-in [filename alias] to)))
                           {} (:namespace-usages normalized))
        lines-of   (memoize (fn [filename]
                              (try (with-open [r (jio/reader (absolute-path src-root filename))]
                                     (vec (line-seq r)))
                                   (catch Exception _ []))))
        read-opts  (fn [sym] (let [{:keys [ns filename]} (var-def sym)]
                               {:auto-resolve (bio/auto-resolver ns (get aliases filename))}))
        index-of   (memoize
                    (fn [sym]
                      (when-let [{:keys [filename row end-row]} (var-def sym)]
                        (let [lines (lines-of filename)
                              slice (when (and row (seq lines))
                                      (subvec lines (min (dec row) (count lines))
                                              (min (or end-row row) (count lines))))]
                          (when (seq slice)
                            (slice/index-form (str/join "\n" slice) (read-opts sym)))))))
        changed-by (into {} (map (juxt :sym identity)) changed)
        seed-nodes (memoize
                    (fn [sym]
                      (let [{:keys [status old-src]} (changed-by sym)
                            idx (index-of sym)
                            old (when (and idx (= :modified status) old-src)
                                  (slice/index-form old-src (read-opts sym)))]
                        (when old (slice/changed-nodes old idx)))))
        void-fns   (into default-void-fns (:void-fns opts))
        ;; the void functions as a var's own file writes them: `ns/f`, `alias/f`, and bare `f`
        ;; inside the namespace that defines it
        void-calls (memoize
                    (fn [filename ns]
                      (let [alias-of (reduce-kv (fn [m a to] (update m to (fnil conj #{}) a))
                                                {} (get aliases filename))]
                        (into #{}
                              (mapcat (fn [f]
                                        (let [fns (symbol (namespace f))]
                                          (cond-> (into [(str f)]
                                                        (map #(str % "/" (name f)))
                                                        (alias-of fns))
                                            (= fns ns) (conj (name f))))))
                              void-fns))))
        slice-opts {:function-macros (into slice/default-function-macros (map name) (:function-macros opts))
                    :sink-names      (into #{}
                                           (comp (filter (fn [[_ sink]] (contains? (:io sink) :write)))
                                                 (map (comp name key)))
                                           sinks)}
        state-var  (fn [k] (when (some-> (namespace k) (str/starts-with? "state.")) (name k)))]
    (fn [v {:keys [seed? callees keywords params?]}]
      (when-let [idx (index-of v)]
        (let [nodes (when seed? (seed-nodes v))]
          (when-not (and seed? (or (empty? nodes) (some zero? nodes)))
            (let [d     (slice/dependence idx
                                          {:nodes    nodes
                                           :symbols  (concat (map name callees) (keep state-var keywords))
                                           :keywords (remove state-var keywords)
                                           :params?  params?}
                                          (let [{:keys [filename ns]} (var-def v)]
                                            (assoc slice-opts :void-calls (void-calls filename ns))))
                  names (into #{} (map name) (:calls d))]
              (assoc d
                     :calls    (into #{} (filter #(contains? names (name %))) (get-in call-graph [:call-out v]))
                     :literals (slice/literal-keywords idx)))))))))

(def ^:private default-opts
  "General defaults (project-specifics come from `<repo-root>/.blast-radius.edn`)."
  {:ns-prefixes ["dataico."]            ; sensible default; override in .blast-radius.edn
   :paths       ["src/main"]
   :out-file    "blast-radius.edn"
   :trust-list  {}})

(defn- repo-config
  "Reads `<repo-root>/.blast-radius.edn` (project config) if present, else `{}`. Keys mirror
   `run` opts: `:ns-prefixes` `:paths` `:sinks-file` `:base-clj-path` `:trust-list` …"
  [repo-root]
  (let [f (jio/file repo-root ".blast-radius.edn")]
    (if (.exists f) (edn/read-string (slurp f)) {})))

(defn- resolve-path
  "Resolves `p` against `repo-root` when relative; returns nil for nil `p`."
  [repo-root p]
  (when p (let [f (jio/file p)] (if (.isAbsolute f) (.getPath f) (.getPath (jio/file repo-root p))))))

(defn- sinks-source
  "Returns a `read-sinks`-able source for `sinks-file`: an explicit (repo-relative or absolute)
   path when configured, else the BUNDLED `sinks.edn` from the tool's classpath."
  [repo-root sinks-file]
  (or (resolve-path repo-root sinks-file)
      (jio/resource "sinks.edn")))

(defn- materialize-file
  "Returns a temp-file path holding `repo-root`'s `rel` at git `ref` (via `git show`), or nil.
   Lets the RAD plugin parse the file version that MATCHES the analyzed tree (ref-b), and the
   prior version (ref-a) for diff-scoping — not whatever the working tree happens to be."
  [repo-root ref rel]
  (try
    (let [{:keys [exit out]} (shell/sh "git" "-C" (str repo-root) "show" (str ref ":" rel))]
      (when (and (zero? exit) (seq out))
        (let [tmp (java.io.File/createTempFile "blast-radius-" ".cljc")]
          (spit tmp out)
          (.getPath tmp))))
    (catch Throwable _ nil)))

(defn- resolve-refs
  "Returns `[ref-a ref-b]` for the comparison. When a single `commit` is supplied it
   expands to `[\"<commit>^\" \"<commit>\"]`; otherwise `ref-a`/`ref-b` are used as-is."
  [{:keys [ref-a ref-b commit]}]
  (cond
    (and ref-a ref-b) [ref-a ref-b]
    commit            [(str commit "^") commit]
    :else             (throw (ex-info "Provide either :commit or both :ref-a and :ref-b"
                                      {:ref-a ref-a :ref-b ref-b :commit commit}))))

(defn- load-analysis
  "Returns the normalized clj-kondo analysis for the repo, analyzed at the TREE OF `ref-b`
   (the NEW side of the comparison) so the static graph is FAITHFUL to the commit under
   analysis — not to whatever HEAD happens to be (the §12/§19 soundness fix). The per-ref
   analysis is cached by tree-SHA under `<repo-root>/.blast-radius` (`analysis/analyze-ref`),
   so the expensive clj-kondo pass runs once per distinct source tree.

   `:cached-analysis` (an explicit EDN path) still overrides — useful for tests/benchmarks and
   for the common `ref-b == HEAD` case where a prebuilt cache already matches the tree.

   Returns `{:normalized … :src-root dir}`. `:src-root` is the directory the pipeline must
   re-read source from (forms by `{:filename :row}`, file slices): the MATERIALIZED ref-b tree
   (so a historical commit's rows match its analysis), or `repo-root` when a `:cached-analysis`
   is supplied (then re-reads come from the working tree)."
  [{:keys [repo-root cached-analysis ref-b cache-dir kondo-bin paths] :as opts}]
  ;; `forms/augment` gives top-level forms that define no var (defmethod, extend-type,
  ;; registrations) a pseudo-var and attributes caller-less usages to their enclosing var.
  (if (and cached-analysis (.exists (jio/file cached-analysis)))
    {:normalized (forms/augment (analysis/normalize (analysis/read-cached cached-analysis) opts) repo-root)
     :src-root   repo-root}
    (let [raw      (analysis/analyze-ref repo-root ref-b (cond-> {}
                                                           cache-dir (assoc :cache-dir cache-dir)
                                                           kondo-bin (assoc :kondo-bin kondo-bin)
                                                           paths     (assoc :paths paths)))
          ;; ensure the ref-b tree exists (idempotent) and re-read source from it.
          src-root (analysis/materialized-tree-dir repo-root ref-b {:paths (or paths ["src"])})]
      {:normalized (forms/augment (analysis/normalize raw opts) src-root)
       :src-root   src-root})))

(defn- declared->profiles
  "Adapts the T5 DECLARED profile map (`{sym {:outputs :source? :io :type :declares-keyword}}`)
   into the §17 io-profile shape blast's edge (B) consumes, so a changed resolver / mutation /
   `defattr` seed carries the keyword(s) it PRODUCES on the supply side (§24 declaration-primary).

     * resolver / mutation -> `:declared-outputs` (its declared output EQL) and `:source?`/`:io`.
     * `defattr`           -> produces its attribute keyword (`:declares-keyword`), making the attr a source
                              of that keyword so a model change fires the data cascade (§28/§29).

   Declared production lands in `:declared-outputs` (NOT `:outputs`), kept DISTINCT from the
   syntactic `:outputs` of T3 so the union in `effective-io` preserves both (§24): a seed keeps
   its full constructed output set, while edge-(B) cascade re-derivation (F2) propagates only
   the declared set."
  [declared]
  (reduce-kv
   (fn [acc sym {:keys [outputs source? io declares-keyword] :as prof}]
     (let [dk       (when (keyword? declares-keyword) declares-keyword)
           produced (into #{} (concat (when (coll? outputs) outputs) (when dk [dk])))]
       (assoc acc sym
              (cond-> {:sym sym :declared-outputs produced :reads (set (:inputs prof))
                       :io (or io {}) :source? (boolean (or source? (seq produced)))
                       :provenance :declared}
                dk (assoc :declares-keyword dk)))))
   {}
   declared))

(def ^:private profile-set-keys
  "io-profile keys whose values are keyword SETS — UNIONed (not replaced) when merging the T3 /
   T4 / T5 layers, so declaration-primary is a UNION (§24), never a subtraction."
  [:outputs :declared-outputs :reads :writes :inputs])

(defn- merge-profile
  "Merges io-profile `b` onto `a`: scalar keys (`:source?`/`:io`/`:file`/`:provenance`/…) take
   `b`'s value (declared precedence for direction), but the keyword-set keys (`profile-set-keys`)
   are UNIONed so no layer's keyword membership is lost (§24)."
  [a b]
  (reduce (fn [m k] (let [u (into (set (get a k)) (get b k))]
                      (cond-> m (seq u) (assoc k u))))
          (merge a b)
          profile-set-keys))

(defn- effective-io
  "Returns the merged effective per-var I/O profile map (§24, declaration-primary UNION):
   the syntactic T3 `io-profiles`, the source-gated T4 `inferred` profiles, and the T5
   `declared` producer profiles, layered with `merge-profile` so keyword-set membership is
   UNIONed across layers (a changed resolver/`defattr`/writer seed keeps BOTH its declared
   output set and its syntactic constructed set; edge (B) never silently loses either)."
  [io-profiles inferred declared]
  (let [declared* (declared->profiles declared)]
    (reduce-kv
     (fn [acc sym prof] (update acc sym merge-profile prof))
     (reduce-kv (fn [acc sym prof] (update acc sym merge-profile prof)) io-profiles inferred)
     declared*)))

(defn- stamp-roles
  "Returns `profiles` with the supply-side ROLE flags blast's `:write-path-supply` rule reads
   (§10): `:writer?` when the var DIRECTLY calls a `:write` sink, `:write-path?` when it
   forward-reaches one through project call edges. Both come from the T3 `io-profiles` sink
   match (not the merged profile, whose `:io` a declaration may have overridden) and the
   project-scoped `call-graph`. Only vars already present in `profiles` are stamped."
  [profiles io-profiles call-graph]
  (let [writers (into #{} (keep (fn [[s p]] (when (get-in p [:io :write?]) s))) io-profiles)
        on-path (into writers (cg/transitive-callers call-graph writers))
        stamp   (fn [m syms k] (reduce (fn [m s] (if (contains? m s) (assoc-in m [s k] true) m)) m syms))]
    (-> profiles (stamp writers :writer?) (stamp on-path :write-path?))))

(defn- under-paths?
  "True when repo-relative `file` lies under one of the analyzed `paths`."
  [paths file]
  (boolean (some (fn [p] (let [p (str/replace (str p) #"/+$" "")]
                           (or (= file p) (str/starts-with? file (str p "/")))))
                 paths)))

(defn- old-side-profiles
  "Returns `{:profiles {seed old-profile} :skipped reason?}` — the OLD-ref (`ref-a`) supply
   profile of every changed var, for blast's `:old-side-supply` rule (§10 supply-side symmetry:
   a production that DISAPPEARS perturbs its readers just as an appearing one does).

   Only the CHANGED FILES are linted at `ref-a` (clj-kondo resolves callee namespaces from each
   file's own `ns` form, so sink matching and `:defined-by` hold without the rest of the tree);
   the result is cached by tree-SHA + file-set, so this adds a small lint, not a second full
   analysis. Each old profile carries its syntactic `:outputs`, its `:declared-outputs`, and
   `:coupled?` — whether the OLD var was write-coupled within the old versions of the changed
   files. An `:added` var gets `{}` (it produced nothing before). A removed/modified var that
   the old analysis cannot see is left out (unknown). Any failure is non-fatal: `:skipped`
   carries the reason and is disclosed on the recall frontier."
  [{:keys [repo-root ref-a cache-dir kondo-bin paths ns-prefixes] :as opts} sinks changed]
  (let [rules   (effective-rules opts)
        depth   (or (:pass-down-depth opts) 2)
        touched (filterv #(contains? #{:removed :modified} (:status %)) changed)
        files   (into (sorted-set) (comp (map :file) (filter #(under-paths? paths %))) touched)
        added   (into {} (comp (filter #(= :added (:status %))) (map (fn [c] [(:sym c) {}]))) changed)]
    (if (empty? files)
      {:profiles added}
      (try
        (let [files    (vec files)
              src-root (analysis/materialized-tree-dir repo-root ref-a {:paths files})
              norm     (-> (analysis/analyze-ref repo-root ref-a
                                                 (cond-> {:paths files}
                                                   cache-dir (assoc :cache-dir cache-dir)
                                                   kondo-bin (assoc :kondo-bin kondo-bin)))
                           (analysis/normalize opts)
                           (forms/augment src-root))
              norm     (update norm :call-usages
                               #(into [] (remove (:registrations (forms/dispatch-edges norm opts))) %))
              io       (fast-symbol-io norm sinks src-root (io-options opts))
              declared (declared->profiles (plugins/analyze-forms norm {:src-root    src-root
                                                                        :macro-kinds (:declaration-macros opts)}))
              graph    (cg/build-call-graph norm {:ns-prefixes ns-prefixes})
              profiles (stamp-roles (reduce-kv (fn [acc sym prof] (update acc sym merge-profile prof)) io declared)
                                    io graph)
              old-of   (fn [sym]
                         (when-let [p (get profiles sym)]
                           (assoc (select-keys p [:outputs :declared-outputs])
                                  :coupled? (blast/write-coupled?
                                             p (map profiles (cg/transitive-callers graph #{sym}))
                                             (boolean
                                              (and (contains? rules :builder-supply)
                                                   (seq (blast/caller-writers graph profiles sym depth #{}))))))))]
          {:profiles (into added (keep (fn [{:keys [sym]}] (when-let [p (old-of sym)] [sym p]))) touched)})
        (catch Throwable t
          {:profiles added
           :skipped  (str "old ref " ref-a ": " (or (ex-message t) (.getName (class t))))})))))

(defn- dynamic-keyword-sites
  "Returns `[{:file :row :var}]` — every runtime keyword-construction site (`(keyword …)`) in
   the analyzed tree (§6/§25 T1: a keyword built at runtime never joins the attribute graph).
   `.cljc` usages reported once per language are de-duplicated by position."
  [normalized]
  (into []
        (comp (filter #(contains? '#{clojure.core/keyword cljs.core/keyword} (:to %)))
              (map (fn [{:keys [filename row col from from-var]}]
                     {:file filename :row row :col col
                      :var  (when (and from from-var) (symbol (str from) (str from-var)))}))
              (distinct)
              (map #(dissoc % :col)))
        (:call-usages normalized)))

(def default-boundaries
  "The call-edge boundaries `blast/fixpoint-reach` does not carry a change across past the var
   that changed (see `edge-facts`), all ON. Ablate with `:boundaries` in `.blast-radius.edn`.
     :platform  — a call is followed only on the platform (clj / cljs) it runs on.
     :reference — a component or mutation named but not invoked is not a call.
     :message   — a mutation invoked in the browser is a message to the server, not a call.
     :dispatch  — a protocol or multimethod dispatch edge carries only a change to the
                  implementation itself (a project's `:dispatch-edges` registries stay calls)."
  #{:platform :reference :message :dispatch})

(def ^:private default-component-macro-names
  #{"defsc" "defsc-form" "defsc-report" "defrouter"})

(defn- usage-lang
  "The platform a call usage runs on: clj-kondo's `:lang` (set for `.cljc` files, one usage
   per platform), else the file extension."
  [{:keys [lang filename]}]
  (or lang (if (and filename (str/ends-with? (str filename) ".cljs")) :cljs :clj)))

(defn edge-facts
  "Returns the boundary facts of the project call graph, from `normalized`'s call usages:

     * `:edge-langs` `{[caller callee] #{lang}}` — the platforms on which `caller` really
       CALLS `callee`. A usage is not a call when it crosses a boundary:
         - `:reference` — a component (`defsc`, `defsc-form`, `defsc-report`, `defrouter`, the
           project's `:component-macros`) or a mutation named without being invoked: a route
           target, a `:router-targets` entry, a modal class, a `:post-mutation` symbol;
         - `:message`   — a `defmutation` invoked on `:cljs`: in the browser that builds a
           transaction element sent to the server; it does not run the mutation's body.
     * `:boundary` `{[caller callee] reason}` — every edge with at least one such usage.

   The fixpoint carries staleness along an edge only on the platforms in `:edge-langs`, and
   across a boundary only from the var that changed (see `blast/fixpoint-reach`)."
  [normalized ns-prefixes component-macros boundaries]
  (let [on?         (fn [b] (contains? boundaries b))
        macro-names (reduce (fn [m {:keys [sym defined-by]}]
                              (cond-> m defined-by (update sym (fnil conj #{}) (name (symbol defined-by)))))
                            {} (:vars normalized))
        comps       (into default-component-macro-names (map name) component-macros)
        component?  (fn [v] (some comps (get macro-names v)))
        mutation?   (fn [v] (contains? (get macro-names v) "defmutation"))
        caller      (fn [{:keys [from from-var]}] (if from-var (symbol (str from) (str from-var)) from))
        ;; spans of composition calls (`comp/get-query X`, `comp/factory X` …): a component named
        ;; inside one is composed — its query, ident or render become part of the caller's
        compose     #{"get-query" "factory" "computed-factory" "get-initial-state" "get-ident"}
        spans       (group-by :filename
                              (filter #(and (:arity %) (contains? compose (str (:name %))) (:end-row %))
                                      (:call-usages normalized)))
        composed?   (fn [{:keys [filename row col]}]
                      (some (fn [{r :row c :col er :end-row ec :end-col}]
                              (and (or (> row r) (and (= row r) (> col c)))
                                   (or (< row er) (and (= row er) (< col ec)))))
                            (get spans filename)))
        callee      (fn [{:keys [to-ns callee]}] (symbol (str to-ns) (str callee)))
        mine?       (fn [s] (let [n (str (or (namespace s) s))] (some #(str/starts-with? n %) ns-prefixes)))]
    (reduce (fn [acc u]
              (let [c (caller u) v (callee u)]
                (if-not (and c (mine? c) (mine? v))
                  acc
                  (let [lang   (usage-lang u)
                        reason (cond (and (on? :reference) (nil? (:arity u)) (or (component? v) (mutation? v))
                                          (not (composed? u)))                                     :reference
                                     (and (on? :message) (= :cljs lang) (mutation? v))                       :message)]
                    (if reason
                      (-> acc
                          (update-in [:edge-langs [c v]] (fnil identity #{}))
                          (update :boundary assoc [c v] reason))
                      (update-in acc [:edge-langs [c v]] (fnil conj #{}) lang))))))
            {:edge-langs {} :boundary {}}
            (:call-usages normalized))))

(defn coerce-boundary-flags
  "Coerces the string values of the command-line flags `--plumbing-keywords :a/b,:c/d`,
   `--hub-threshold n`, `--presentation-prefixes a.,b.|none` and
   `--boundaries platform,reference|none`, `--effect-only name|skip`, `--pass-down-depth n` and
   `--slicing false` in `pairs` (`{flag-keyword string}`). Shared by the run and `evaluate`
   commands."
  [pairs]
  (let [csv (fn [s] (mapv str/trim (str/split s #",")))]
    (cond-> pairs
      (:plumbing-keywords pairs)     (update :plumbing-keywords #(into #{} (map (fn [k] (keyword (subs k 1)))) (csv %)))
      (:hub-threshold pairs)         (update :hub-threshold parse-long)
      (:effect-only pairs)           (update :effect-only keyword)
      (:pass-down-depth pairs)       (update :pass-down-depth parse-long)
      (:slicing pairs)               (update :slicing #(not= "false" %))
      (:presentation-prefixes pairs) (update :presentation-prefixes #(if (= "none" %) [] (csv %)))
      (:boundaries pairs)            (update :boundaries #(if (= "none" %) #{}
                                                             (into #{} (map (fn [b] (keyword (str/replace b #"^:" "")))) (csv %)))))))

(defn dispatch-pairs
  "Returns `#{[dispatcher implementation]}` — the dispatch edges (`forms/dispatch-edges`) that cross
   the `:dispatch` boundary: a protocol method or multimethod with TWO OR MORE implementations in
   the project. A dispatcher with one implementation is an indirect call, not polymorphism; a
   project's `:dispatch-edges` registries stay calls. `project-sym?` scopes both ends."
  [edges project-sym?]
  (let [poly  (filterv (fn [{:keys [from to kind]}]
                         (and (#{:protocol :multimethod} kind) (project-sym? from) (project-sym? to)))
                       edges)
        impls (update-vals (group-by :from poly) #(count (into #{} (map :to) %)))]
    (into #{} (keep (fn [{:keys [from to]}] (when (> (impls from 0) 1) [from to]))) poly)))

(defn blast-inputs
  "Builds everything `blast/blast-radius` needs for the range in `opts` (same `opts` as `run`):
   analyzes the tree at ref-b, builds the call and attribute graphs, the effective I/O
   profiles, the changed vars and their old-side supply. Returns

     `{:refs [ref-a ref-b] :out-file path :opts merged-opts :rad rad-plugin-result-or-nil
       :args {…}}`

   where `:args` is the argument map for `blast/blast-radius` and `:opts` the options in force
   (defaults < `.blast-radius.edn` < `opts`). Split out of `run` so a caller
   can generate SEVERAL radii over one build — e.g. `blast-radius.evaluate` re-seeds the same
   graphs with one changed file at a time."
  [opts]
  (let [repo-root       (or (:repo-root opts) (System/getProperty "user.dir"))
        ;; merge order: general defaults < project `.blast-radius.edn` < explicit opts.
        {:keys [ns-prefixes sinks-file base-clj-path out-file trust-list] :as opts}
        (merge default-opts (repo-config repo-root) opts {:repo-root repo-root})
        [ref-a ref-b] (resolve-refs opts)
        ;; (1) static analysis of the tree AT ref-b (faithful per-ref, cached by tree-sha;
        ;;     an explicit :cached-analysis still overrides). `src-root` is where the pipeline
        ;;     re-reads source (the materialized ref-b tree) so forms/rows match the analysis.
        {:keys [normalized src-root]} (load-analysis (assoc opts :ref-b ref-b))
        ;; a `:refer` in an `ns` form imports a var; it is not a call of it
        normalized      (update normalized :call-usages #(into [] (remove :refer) %))
        ;; (1.5) dynamic dispatch (§32.1): a multimethod calls its methods, a protocol fn its
        ;; implementations, a configured dispatcher what is registered with it. A `defmethod`
        ;; registration is NOT a call of the multimethod, so those usages are dropped.
        dispatch        (forms/dispatch-edges normalized opts)
        normalized      (update normalized :call-usages #(into [] (remove (:registrations dispatch)) %))
        project-sym?    (fn [s] (let [n (or (namespace s) (str s))]
                                  (boolean (some #(str/starts-with? n %) ns-prefixes))))
        ;; (2) call graph scoped to ns-prefixes, UNION synthetic CUD edges (§22.1, optional).
        base-graph      (cg/build-call-graph normalized {:ns-prefixes ns-prefixes})
        synthetic       (concat
                         (plugins/synthetic-edges {:base-clj-path (resolve-path src-root base-clj-path)})
                         ;; `:from` CALLS `:to`: dispatcher -> member
                         (for [{:keys [from to]} (:edges dispatch)
                               :when (and (project-sym? from) (project-sym? to))]
                           {:from from :to to}))
        call-graph      (reduce
                         (fn [g {:keys [from to]}]
                           (-> g
                               (update-in [:call-out from] (fnil conj #{}) to)
                               (update-in [:call-in to] (fnil conj #{}) from)))
                         base-graph
                         synthetic)
        ;; (2.5) boundary facts per call edge (see `edge-facts`): the platforms each edge is a
        ;;       real call on, and the edges that cross a reference/message/dispatch boundary.
        boundaries      (if (contains? opts :boundaries) (set (:boundaries opts)) default-boundaries)
        call-graph      (cond-> (merge call-graph
                                       (edge-facts normalized ns-prefixes (:component-macros opts) boundaries))
                          (not (contains? boundaries :platform))
                          (update :edge-langs update-vals #(if (seq %) #{:clj :cljs} %))
                          (contains? boundaries :dispatch)
                          ;; only real polymorphism: a dispatcher with one implementation is
                          ;; an indirect call, not a boundary
                          (assoc :dispatch-pairs (dispatch-pairs (:edges dispatch) project-sym?)))
        ;; (3) keyword index (row-range attribution, §20).
        kw-index        (ki/keyword-index (or (:analysis normalized) normalized))
        ;; (4) direct I/O profiles (T3) + declarative profiles (T5 plugins).
        rules           (effective-rules opts)
        all-sinks       (bio/read-sinks (sinks-source repo-root sinks-file))
        ;; rule `:wire-writes` (optional): client->server sinks count as write sinks only when on.
        wire-sinks      (into #{} (keep (fn [[sym sink]] (when (:wire? sink) sym))) all-sinks)
        sinks           (if (contains? rules :wire-writes) all-sinks (reduce dissoc all-sinks wire-sinks))
        io-profiles     (fast-symbol-io normalized sinks src-root (io-options opts))
        macro-kinds     (:declaration-macros opts)
        declared        (plugins/analyze-forms normalized {:src-root src-root :macro-kinds macro-kinds})
        ;; (5) keyword dictionary (T1) — RAD universe widened with declared kws.
        declared-kws    (into #{} (keep :declares-keyword) (vals declared))
        dictionary      (dict/build-dictionary normalized kw-index
                                               {:rad-attrs          declared-kws
                                                :ownership-keywords (:ownership-keywords opts)})
        ;; (6) changed vars over the git range.
        changed         (changed/changed-vars {:repo-root repo-root :ref-a ref-a :ref-b ref-b})
        ;; (7) global producer/consumer attribute graph (§28/§29).
        ;;     The keyword-index reader join is applied only as a BACKSTOP for vars the
        ;;     classifier could not read; everywhere else the positional roles are the readers.
        backstop        (unparsed-backstop normalized io-profiles)
        attribute-graph (ag/build-attribute-graph {:declared-profiles declared
                                                   :io-profiles       io-profiles
                                                   :kw-index          {:kw->vars backstop}
                                                   :body-readers?     (contains? rules :declared-body-reads)
                                                   :dictionary        dictionary})
        ;; (8) source-gated inferred I/O (T4) and the merged effective profiles.
        ;; a caller contributes to a writer's inferred writes only what it hands that writer
        index-of        (var-indexer normalized src-root)
        inferred        (infer/inferred-io normalized call-graph io-profiles declared
                                           {:handed (fn [caller writer]
                                                      (some-> (index-of caller)
                                                              (slice/keywords-handed-to #{(name writer)})))})
        ;; ns -> source file, so call-graph nodes that are NOT clj-kondo var-definitions
        ;; (e.g. macro-registered job vars) still resolve to a review FILE (§27.1) instead
        ;; of collapsing into a nil-file bucket. File is attributed by the node's namespace.
        ns->file        (persistent!
                         (reduce (fn [m {:keys [ns filename]}]
                                   (cond-> m (and ns filename (not (get m ns)))
                                           (assoc! ns filename)))
                                 (transient {}) (:vars normalized)))
        fill-file       (fn [profiles syms]
                          (reduce (fn [p s]
                                    (if (or (not (symbol? s)) (get-in p [s :file]))
                                      p
                                      ;; qualified var -> file of its namespace; bare
                                      ;; ns-fallback node -> file of that namespace itself.
                                      (if-let [f (or (get ns->file (some-> (namespace s) symbol))
                                                     (get ns->file s))]
                                        (assoc-in p [s :file] f)
                                        p)))
                                  profiles syms))
        effective       (-> (effective-io io-profiles inferred declared)
                            (fill-file (keys (:call-in call-graph)))
                            (fill-file (keys (:call-out call-graph))))
        ;; (9) declarative seeds (defattr/defsc/…) — edge-(A) suppressed under F4 (§29 data edge).
        decl-macro?     (fn [{:keys [defined-by]}]
                          (and defined-by
                               (or (contains? blast/declarative-macro-names (name defined-by))
                                   (contains? macro-kinds defined-by))))
        declarative-vars (into #{} (comp (filter decl-macro?) (map :sym)) (:vars normalized))
        declarative-seeds (into #{} (filter declarative-vars) (map :sym changed))
        ;; F5 gate-vars: plain `def` DATA registries (call-staleness does not propagate through).
        gate-vars       (into #{}
                              (comp (filter (fn [{:keys [defined-by]}]
                                              (= "def" (some-> defined-by name))))
                                    (map :sym))
                              (:vars normalized))
        ;; F5 data-side companion (registry passthrough): F5 removes the CALL-staleness through a
        ;; `def` registry, but a reader of a registry that LISTS attribute vars genuinely consumes
        ;; those attrs' keywords (a RAD form's `fo/attributes` built from an attr-list `def`). So
        ;; re-establish that as a DATA edge: each registry `def` re-exports the keywords declared
        ;; by the attr-vars it references to its DIRECT readers (§29 declared-consumer recall;
        ;; bounded to direct readers, so the ~4000-caller transitive explosion stays closed).
        var->declared-kws (into {}
                                (keep (fn [[s p]]
                                        (let [ks (into #{} (concat
                                                            (when (keyword? (:declares-keyword p)) [(:declares-keyword p)])
                                                            (when (coll? (:outputs p)) (:outputs p))))]
                                          (when (seq ks) [s ks]))))
                                declared)
        attribute-graph (reduce
                         (fn [g D]
                           (let [kws     (into #{} (mapcat var->declared-kws) (get-in call-graph [:call-out D]))
                                 readers (get-in call-graph [:call-in D])]
                             (if (and (seq kws) (seq readers))
                               (reduce (fn [g k] (update-in g [k :consumers] (fnil into #{}) readers)) g kws)
                               g)))
                         attribute-graph
                         gate-vars)
        ;; (9.5) RAD minted-resolver plugin (§22.1/§28.5): synthesize the resolvers RAD mints for
        ;; registered identity attrs so their outputs join Edge B, and surface competing-producer
        ;; collisions. Enabled by `.blast-radius.edn :rad-resolvers {:model-file … :registry-def …}`.
        var-loc         (into {} (map (fn [{:keys [sym filename row]}] [sym {:file filename :line row}]))
                              (:vars normalized))
        rad-cfg         (:rad-resolvers opts)
        rad-registry-def (or (:registry-def rad-cfg) 'auto-resolved-attributes)
        ;; parse model.cljc AT ref-b (matches the analyzed tree); fall back to working tree.
        ;; parse the ref-b model.cljc from the materialized tree (src-root), matching the analysis.
        rad-model-path  (when (:model-file rad-cfg) (resolve-path src-root (:model-file rad-cfg)))
        rad-prior-syms  (when (:model-file rad-cfg)
                          (some-> (materialize-file repo-root ref-a (:model-file rad-cfg))
                                  (rr/parse-registry rad-registry-def)
                                  :registry-symbols))
        rad             (when (and (:model-file rad-cfg) (.exists (jio/file rad-model-path)))
                          (rr/minted-resolvers
                           {:declared declared
                            :model-clj-path rad-model-path
                            :model-rel (:model-file rad-cfg)
                            :var-loc var-loc
                            :registry-def rad-registry-def
                            :prior-registry-symbols rad-prior-syms}))
        ;; minted outputs become Edge-B producers sourced at the registry var, so changing the
        ;; registry blasts to consumers of the minted keywords.
        attribute-graph (if rad
                          (reduce (fn [g k] (update-in g [k :producers] (fnil conj #{}) (:registry-sym rad)))
                                  attribute-graph (:minted-keywords rad))
                          attribute-graph)
        effective       (if rad
                          (update effective (:registry-sym rad)
                                  (fn [p] (merge {:sym (:registry-sym rad) :file (:registry-file rad)} p
                                                 {:source?          true
                                                  :outputs          (into (set (:outputs p)) (:minted-keywords rad))
                                                  :declared-outputs (into (set (:declared-outputs p)) (:minted-keywords rad))})))
                          effective)
        ;; (9.7) supply-side ROLE flags (§10): who writes / is on a write path. Stamped last so
        ;; neither a declaration's `:io` nor the RAD registry merge can mask the T3 sink match.
        effective       (stamp-roles effective io-profiles call-graph)
        ;; (9.75) EGRESS: a library whose read sinks are never `:source?` (HTTP, a queue) is an
        ;;        outbound transport — what is written there does not come back to this
        ;;        project's readers as data. A writer whose every write sink is one is marked.
        egress-sinks    (let [by-ns   (group-by (comp namespace key) all-sinks)
                              egress? (fn [entries] (and (some #(contains? (:io (val %)) :read) entries)
                                                         (not-any? #(:source? (val %)) entries)))]
                          (into #{} (comp (filter (comp egress? val)) (mapcat val) (map key)) by-ns))
        effective       (update-vals effective
                                     (fn [p]
                                       (let [ws (filter #(contains? (:io (get all-sinks %)) :write)
                                                        (get-in p [:io :sinks]))]
                                         (cond-> p
                                           (and (seq ws) (every? egress-sinks ws)) (assoc :egress-only? true)))))
        ;; (9.8) OLD-ref supply of the changed vars (§10 supply-side symmetry; changed files only).
        old-side        (when (contains? rules :old-side-supply)
                          (old-side-profiles (assoc opts :ref-a ref-a) sinks changed))]
    {:refs     [ref-a ref-b]
     :out-file out-file
     :opts     opts
     :rad      rad
     :args     {:changed         changed
                :call-graph      call-graph
                :attribute-graph attribute-graph
                :inferred-io     effective
                :io-profiles     effective
                :dictionary      dictionary
                :trust-list      trust-list
                :fixes           (:fixes opts)
                :rules           rules
                :old-profiles    (:profiles old-side)
                :pass-down-depth (:pass-down-depth opts)
                :plumbing-keywords (some-> (:plumbing-keywords opts) set)
                :hub-threshold   (:hub-threshold opts)
                :presentation-prefixes (:presentation-prefixes opts)
                :sink-vars       (set (keys all-sinks))
                ;; code namespaces outside the project: the keywords they qualify are a
                ;; library's envelope keys (F1)
                ;; (and their dotted prefixes: `:ring/request` is Ring's), except a namespace a
                ;; declared attribute uses — that one is the project's domain
                :library-namespaces (let [libs   (into #{}
                                                       (comp (keep #(some-> (:to %) str))
                                                             (remove (fn [n] (some #(str/starts-with? n %) ns-prefixes))))
                                                       (:namespace-usages normalized))
                                          prefix (fn [n] (let [segs (str/split n #"\.")]
                                                           (map #(str/join "." (take % segs)) (range 1 (inc (count segs))))))
                                          domain (into #{} (keep #(when (keyword? %) (namespace %))) declared-kws)]
                                      (into #{} (comp (mapcat prefix) (remove domain)) libs))
                ;; §33 dependence slice: labels each coupling :value / :effect (ordering only)
                :dependence      (when (get opts :slicing true)
                                   (dependence-fn {:normalized normalized :src-root src-root
                                                   :changed changed :call-graph call-graph
                                                   :sinks sinks :opts opts}))
                :effect-only     (:effect-only opts)
                :frontier        (cond-> {:dynamic-keyword-sites (dynamic-keyword-sites normalized)
                                          :sink-namespaces       (into #{} (keep namespace) (keys sinks))}
                                   (seq backstop)      (assoc :unparsed-vars
                                                              (count (into #{} (mapcat val) backstop)))
                                   (:skipped old-side) (assoc :old-side-skipped (:skipped old-side))
                                   (not (contains? rules :wire-writes))
                                   (assoc :wire-sinks-off (count wire-sinks)))
                :declarative-seeds declarative-seeds
                :gate-vars       gate-vars}}))

(defn run
  "Runs the full Blast Radius pipeline against a git repository and writes the
   §23 candidate set to `:out-file`. Returns the path (string) to the written EDN.

   Idempotent: re-running with the same inputs reproduces the same file. The emitted
   `blast-radius.edn` is the COMPLETE named set (§7 — name everything); it is never budget-
   truncated or class-suppressed. The ONLY removal is the user's declared `:trust-list`,
   disclosed on the §23 recall frontier printed to stdout.

   `opts` (merged over the dataico defaults) is a map of:

     * `:repo-root`       - (required) the git working-tree root to analyze.
     * `:ref-a` / `:ref-b`- the OLD/NEW git refs to compare.
     * `:commit`          - a single commit; expands to `<commit>^..<commit>`.
     * `:ns-prefixes`     - namespace-prefix strings scoping the call graph (e.g. `[\"dataico.\"]`).
     * `:sinks-file`      - path to the curated sink registry (`resources/sinks.edn`).
     * `:base-clj-path`   - path to the dataico CUD model file (synthetic edges, §22.1).
     * `:out-file`        - where to write `blast-radius.edn`.
     * `:trust-list`      - optional `{:keywords #{kw} :vars #{sym} :namespaces #{\"prefix\"}}`
                            the user explicitly asserts unbreakable/out-of-scope (§7 lever 2).
                            Defaults to `{}` ⇒ the complete named set; every exclusion is
                            disclosed on the recall frontier.
     * `:cached-analysis` - optional path to a cached clj-kondo analysis EDN (§12 fast path).
     * `:fixes` / `:rules`- optional subsets of `blast/default-fixes` / `blast/default-rules`
                            (ablation); both default to ALL.
     * `:extra-rules`     - optional subset of `blast/optional-rules` to turn ON in addition
                            (`:reader-callers`, `:wire-writes`).
     * `:component-macros`- names of the project's own `defsc`-like macros (their `:query` /
                            `:ident` are reads, fix `:f6`).
     * `:sink-ns-aliases` - `{wrapper-ns underlying-ns}`: project namespaces that re-export an
                            I/O library under the same fn names (merged over the built-ins).
     * `:declaration-macros` - `{fq-macro-sym :resolver|:mutation|:attribute}`: project
                            wrapper macros that keep a stock declaration shape.
     * `:ownership-keywords` - the tenant-identity keyword(s) (§27.3 `:ownership` class;
                            default `#{:company/id}`).
     * `:dispatch-edges`  - `{registrar-fq-sym dispatcher-fq-sym}`: project registration
                            calls and the fn that dispatches to what they register (§32.1).
     * `:state-mutators`  - names of project fns that mutate their first argument, beyond
                            `swap!`/`reset!`/… (rule `:state-supply`, §32.2).
     * `:definition-forms`- fq symbols of forms `(head :some/key …)` that define that key
                            (added to `default-definition-forms`: `clojure.spec.alpha/def`).
     * `:plumbing-keywords` - keywords that are infrastructure (a connection, an audit tag) read
                            by nearly everything. A change that supplies one is reported as
                            HIGH RISK (`:high-risk`, with its reader count) instead of naming
                            every reader.
     * `:presentation-prefixes` - namespace prefixes of UI code (`[\"myapp.ui.\"]`): reached vars
                            there are named but supply no keywords (see `blast/fixpoint-reach`).
     * `:boundaries`       - subset of `default-boundaries` to apply (default all).
     * `:hub-threshold`    - integer: treat ANY keyword read from at least this many files like a
                            `:plumbing-keywords` entry (HIGH RISK, readers not enumerated).
                            Off by default, so the radius stays complete.
     * `:pass-down-depth` - call hops rules `:pass-down-supply` and `:builder-supply` look
                            for a writer (default 2; 0 turns both off).
     * `:slicing`         - false to skip the §33 dependence slice (no `:dependence` labels).
     * `:function-macros` - names of project macros with a `defn` shape, so the slice knows
                            their last body form is the value (added to the built-ins).
     * `:void-fns`        - fq symbols of fns/macros called only for their effect, so the
                            slice carries nothing through a call of one (added to
                            `default-void-fns`: `clojure.tools.logging`, timbre).
     * `:effect-only`     - `:name` (default) keeps couplings the slice finds effect-only,
                            ranked last; `:skip` leaves them out (disclosed)."
  [opts]
  (let [{:keys [refs out-file rad args]} (blast-inputs opts)
        [ref-a ref-b]   refs
        ;; (10) blast radius generation (§23/§24/§25/§27).
        result          (blast/blast-radius args)
        ;; Record the actual refs in the run metadata (audit/idempotence). RAD collisions are a
        ;; TOP-LEVEL section (§28.5) — they sort above ordinary candidates.
        result          (cond-> (assoc-in result [:run :refs-compared] [ref-a ref-b])
                          rad (assoc :collisions (:collisions rad)))
        out             (jio/file out-file)
        frontier        (get-in result [:run :recall-frontier])
        affected        (count (:candidates result))
        collisions      (:collisions result)]
    (with-open [w (jio/writer out)]
      (binding [*out* w
                *print-namespace-maps* false]
        (pprint/pprint result)))
    (println "Blast Radius:" ref-a ".." ref-b)
    (when (seq collisions)
      (let [intro (filterv :introduced? collisions)]
        (println)
        (println "⚠ RESOLVER COLLISIONS:" (count collisions) "minted output keyword(s) also produced by a hand-written resolver"
                 (str "(" (count intro) " introduced by this change)"))
        (run! (fn [{:keys [output-keyword introduced? producers]}]
                (println (if introduced? "  »" "   ") output-keyword
                         (str "— " (count producers) " producers:"))
                (run! (fn [{:keys [kind file line sym]}]
                        (println "        " (name kind) (str file ":" line) (str "(" sym ")")))
                      producers))
              (concat intro (remove :introduced? collisions)))
        (println)))
    (println "Affected files:" affected
             (str "(named couplings " (get-in result [:run :named-count])
                  ", trust-list excluded " (get-in result [:run :trust-list-excluded]) ")"))
    (when (seq (get-in result [:run :named-by-hop]))
      (println "Couplings by derivation hop:"
               (str/join ", " (map (fn [[h n]] (str "hop " h ": " n)) (get-in result [:run :named-by-hop])))))
    (when (seq (get-in result [:run :named-by-dependence]))
      (println "Couplings by dependence (§33):"
               (str/join ", " (map (fn [[d n]] (str (name d) ": " n)) (get-in result [:run :named-by-dependence])))))
    (println "Recall frontier (§23/§25):")
    (run! (fn [line] (println "  -" (str line))) frontier)
    (.getPath out)))

(defn- flag-pairs
  "Returns `{:flag value}` for the `--flag value` pairs in `args`."
  [args]
  (into {}
        (comp (partition-all 2)
              (keep (fn [[k v]]
                      (when (and k (str/starts-with? (str k) "--"))
                        [(keyword (subs (str k) 2)) v]))))
        args))

(defn review-command
  "`blast-radius review [<blast-radius.edn>] [--verdicts verdicts.edn] [--batch n]` — prints the
   verdict-gated review plan (`blast-radius.review/plan`) as EDN: the candidates to adjudicate
   next, those waiting on an open verdict, and those every path to which has been judged
   `:clear`. The verdicts file is an EDN map `{var-sym :affected|:clear}`. Returns the plan."
  [args]
  (let [positional (take-while #(not (str/starts-with? (str %) "--")) args)
        pairs      (flag-pairs (drop (count positional) args))
        plan       (review/plan-files (or (first positional) (:out-file default-opts))
                                      (:verdicts pairs)
                                      (cond-> {} (:batch pairs) (assoc :batch (parse-long (:batch pairs)))))]
    (binding [*print-namespace-maps* false]
      (pprint/pprint plan))
    plan))

(defn -main
  "CLI entry point. Usage:

     blast-radius <A>..<B>            # compare two refs (e.g. $(git merge-base main HEAD)..HEAD)
     blast-radius <commit>            # a single commit (expands to <commit>^..<commit>)
     blast-radius <range> [--flags]
     blast-radius review [<blast-radius.edn>] [--verdicts f.edn] [--batch n]
     blast-radius evaluate [<rev>] [--commits n] [--max-files n] [--out-file f.edn]

   Repo defaults to the CURRENT DIRECTORY; project config is read from `.blast-radius.edn`.
   Flags (`--key value`): `--repo-root`, `--out-file`, `--paths a,b`, `--ns-prefixes a,b`,
   `--cache-dir`, `--kondo-bin`, `--cached-analysis`, `--extra-rules reader-callers,wire-writes`,
   `--effect-only name|skip`, `--pass-down-depth n`, `--slicing false`,
   and the trust-list (§7 lever 2):
   `--plumbing-keywords :a/b,:c/d`, `--trust-keywords :a/b,:c/d`, `--trust-vars ns/x,ns/y`, `--trust-namespaces a.b,c.d`."
  [& args]
  (case (first args)
    "review"   (review-command (rest args))
    ;; resolved at runtime: `blast-radius.evaluate` is built on this namespace
    "evaluate" ((requiring-resolve 'blast-radius.evaluate/command) (rest args))
    (let [positional (remove #(str/starts-with? (str %) "--") (take-while #(not (str/starts-with? (str %) "--")) args))
          flag-args  (drop (count positional) args)
          pairs      (flag-pairs flag-args)
          csv->vec  (fn [s] (when s (mapv str/trim (str/split s #","))))
          csv->set  (fn [s f] (when s (into #{} (map (comp f str/trim)) (str/split s #","))))
          range-arg (first positional)
          refs      (cond
                      (and range-arg (str/includes? range-arg "..")) (str/split range-arg #"\.\.+")
                      range-arg                                       [:commit range-arg])
          trust     (cond-> {}
                      (:trust-keywords pairs)   (assoc :keywords   (csv->set (:trust-keywords pairs) #(keyword (subs % 1))))
                      (:trust-vars pairs)       (assoc :vars       (csv->set (:trust-vars pairs) symbol))
                      (:trust-namespaces pairs) (assoc :namespaces (csv->set (:trust-namespaces pairs) identity)))
          opts      (cond-> (coerce-boundary-flags (dissoc pairs :trust-keywords :trust-vars :trust-namespaces))
                      (:ns-prefixes pairs) (update :ns-prefixes csv->vec)
                      (:paths pairs)       (update :paths csv->vec)
                      (:extra-rules pairs) (update :extra-rules csv->set keyword)
                      (= :commit (first refs)) (assoc :commit (second refs))
                      (and refs (not= :commit (first refs))) (assoc :ref-a (first refs) :ref-b (second refs))
                      (seq trust)          (assoc :trust-list trust))]
      (run opts)))
  (shutdown-agents))
