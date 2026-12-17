(ns blast-radius.blast
  "T6 — the blast-radius orchestrator (design §10/§23/§24/§25/§27).

   Ties T1–T5 together and emits the candidate set the §5 fan-out consumes. The
   blast radius is computed as a TRANSITIVE LEAST FIXPOINT over the union of two edge
   kinds (§23 step 4):

     * Edge (A) — CALL edges, ALWAYS. A caller is stale whenever a callee it
       (transitively) depends on changed. Walked over the call-graph `:call-in`
       adjacency (callers).
     * Edge (B) — DATA edges, only fired from the SUPPLY side. When a changed (or
       reached) var PRODUCES a keyword `K` — it is write-coupled / declares output,
       see `default-rules` — every var that READS `K` (a consumer in the attribute
       graph) is reached. Crucially, a reached var that is *itself a producer*
       re-derives and produces `K'` — `K'` is fed back into the perturbed-supply set
       and the walk CONTINUES. This is the derived-data cascade (`:invoice/items ->
       :doc.analytics/total -> accounting`, §22.1): pure readers re-derive nothing and
       terminate, so depth is bounded by the number of derivation/cache layers, not by
       fan-out.

   Every reached var keeps its DERIVATION (hop, connecting keyword and who perturbed it,
   stale callee, originating change) — the §9 provenance the precision pass is prompted with.

   Ranking (§23 step 6 / §27.3) is purely local: keyword signal-class, keyword IDF
   specificity, and delta-role (produces/manages vs reads/carries). NO graph distance.
   Output is keyed to AFFECTED FILES (§27.1) — one review unit per file."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]))

(def default-fixes
  "Structural supply-side false-edge eliminations (design §7 lever 1), all ON by default.
   Each independently reduces edge-(B) OVER-PRODUCTION — the verified cause of hub-keyword
   blast saturation (a 2-keyword seed reaching ~1700 files because ~500–700 vars are credited
   with 'producing' `:db/id`/`:company/id` and §23.4 re-derivation re-injects those hubs):

     :f1 — STRUCTURAL non-domain keyword families are never edge-(B) supply keywords:
            Datomic structural keys (`:db/*`, `:db.*`), Fulcro client-local state (`:ui/*`),
            and clj-kondo synthetic/alias artifacts (namespace contains `?`). These never
            mediate persisted/cross-process domain coupling.
     :f2 — SYNTACTIC `:outputs` (co-occurrence in a body) do NOT count as production; only
            DECLARED outputs (declaration-primary §29) and inferred write-path keywords (§21
            `:writes`) supply. A var produces what it WRITES/DECLARES, not every kw it mentions.
     :f3 — IDENTITY / OWNERSHIP keywords (`:*/id`, `:company/id`; §27.3 classes) do not
            RE-INJECT during cascade re-derivation. A SEED that directly manages such a key
            still fans out (seed supply keeps them); a re-derived intermediate source merely
            carrying a tenant/identity key does not re-fan-out on it — that is the saturator.
     :f4 — EDGE-A SUPPRESSION FOR DECLARATIVE SEEDS. A changed RAD/Fulcro DECLARATION
            (`defattr`/`defsc`/`defsc-form`/`defsc-report`/`defresolver`/`defmutation`/
            `defssattr`) couples to the rest of the app via the §29 DATA edge, not by call-
            staleness: its var is REFERENCED as data (e.g. listed in an attribute registry
            with ~4000 transitive callers), so its transitive-caller closure is a false edge.
            A declarative seed keeps its edge-(B) data fan-out but contributes NO edge-(A)
            call closure. Non-declarative (function/`def`) seeds keep edge (A).
     :f5 — EDGE-A DOES NOT PROPAGATE THROUGH `def` DATA REGISTRIES. Call-staleness chains
            through FUNCTIONS; a plain `def` (attribute list / lookup table / entities
            registry) is DATA — its consumers couple to its VALUE (edge B), not behaviorally.
            So when the edge-(A) up-traversal reaches an intermediate `def` var, it is INCLUDED
            but its callers are NOT followed (the registry-membership amplification that gives
            every attribute ~4000 transitive callers). The seed itself always expands, so a
            changed registry's direct consumers are kept. CAVEAT: a `def`-bound CALLABLE
            (factory/partial/comp) is gated too — a narrow recall risk the precision pass
            should watch; ablate `:f5` to disable.
     :f6 — QUERY-POSITION KEYWORDS ARE READS, NEVER PRODUCTION. Applied by the T3 classifier
            (`blast-radius.io/classify-roles`), not here: a keyword inside a Datalog query, a
            component `:query`/`:ident`, a pull pattern handed to a `:pattern-arg` sink (or the
            `def` holding one), or under `=`/`contains?`/`case` names an attribute to DEMAND
            it. Before this, a pull-pattern join `{:invoice/items [...]}` was a map key and
            so an OUTPUT, and every plain keyword in a query was ambiguous (both) — the
            commonest way a reader was credited with supplying what it reads."
  #{:f1 :f2 :f3 :f4 :f5 :f6})

(def declarative-macro-names
  "Names (namespace-independent) of the RAD/Fulcro DECLARATION macros whose vars couple via
   the §29 data edge, not call-staleness (used by F4). Matched on `:defined-by` macro NAME so
   the rule is portable across the RAD/Fulcro/project namespaces that re-export them."
  #{"defattr" "defsc" "defsc-form" "defsc-report" "defresolver" "defmutation" "defssattr"})

(def default-rules
  "Supply-side ROLE rules (design §10 / formal-model §1.3–§2), all ON by default. Unlike
   `default-fixes` (which REMOVE false edges) these decide WHICH vars are on the supply side of
   edge (B) and which supply perturbations seed it. Ablate by passing a subset as `:rules`.

     :write-path-supply — A var supplies keywords because it is WRITE-COUPLED, never because it
            READS. §10 defines a source as a var `on a write path … or that declares output`;
            the earlier gate used the T4 `:source?` flag instead, which means `calls a :source?
            READ sink` (§21.1, the read-inference notion). That inverted the supply side for
            hand-written code: a changed pure writer (`d/transact` only) named NO readers, while
            a changed pure reader (`d/q`) fanned out on every keyword it mentions. With this rule
            a SEED supplies its constructed keywords iff `write-coupled?`; a reached (non-seed)
            var re-derives iff `producer?`. Ablating restores the legacy `:source?` gate.
     :stale-producers — formal-model rule (RB') applied to CALL-reached vars. A caller that is
            stale by edge (A) and is itself a producer (direct writer / declared output)
            re-derives its supply exactly as a data-reached reader does. This is what carries a
            changed pure helper to the readers of what its caller persists, and a changed
            resolver helper across the wire to the client queries of that resolver's output.
     :old-side-supply — §10 supply-side SYMMETRY: a production that DISAPPEARS (deleted
            writer/resolver, or a surviving var that stops producing K) perturbs K's readers
            exactly as an appearing one does. The old (`ref-a`) profile of every changed var is
            supplied as `:old-profiles`; its produced keywords join the seed supply.
     :state-supply — SHARED MUTABLE STATE is a data edge. A `def`-held atom / ref / agent /
            volatile, or a var that is rebound (`binding`, `with-redefs`, `alter-var-root`),
            couples the vars that MUTATE it to the vars that READ it with no call path and
            no keyword between them. Applied where profiles are built (`blast-radius.cli`):
            a mutator writes the key `:state.<ns>/<var>` and is a writer; every var that
            references the state var reads that key. From there it is ordinary edge (B).
     :pass-down-supply — A var supplies what its CALLEES write with the values it hands them.
            `(defn compute-and-store! [conn x] (store! conn (* x 2)))` constructs no keyword,
            yet a change to it changes what `store!` persists under `:calc/result`. A changed
            var, and every caller stale by edge (A), supplies the keywords the direct
            writers it forward-reaches within `:pass-down-depth` call hops construct (default
            2; `def` data registries are not walked through) — and the keywords a callee
            BETWEEN it and such a writer constructs (`handler -> build-and-store! -> facade`:
            the middle function names the attribute). A stale caller also supplies
            what it constructs ITSELF when such a writer is in reach — the map it builds and
            hands to a project facade over the database library. Recorded per changed var as
            `:supply :passed-down`. Whether the changed value really flows into the call is
            the dependence pass's question (`:dependence :value|:effect`); here it is named.
     :builder-supply — A var supplies what it BUILDS for a caller that hands it to a writer.
            `(defn totals [inv] {:invoice/total …})` is pure, and so is everything it calls;
            `(defn recalculate! [conn inv] (store! conn (totals inv)))` constructs nothing, and
            `store!` writes whatever map it is given. The attribute is named in one function
            and written two calls away. A changed var, and every caller stale by edge (A),
            supplies the keywords it constructs when one of its callers within
            `:pass-down-depth` hops up reaches a direct writer within as many hops down
            (`caller-writers`). A changed var is then on the supply side with all that entails
            (`:appeared` / `:disappeared`); a stale caller's keys are recorded as `:built-for`."
  #{:write-path-supply :stale-producers :old-side-supply :state-supply :pass-down-supply
    :builder-supply})

(def optional-rules
  "Role rules that are implemented but OFF by default, because their effect on named-set size
   has not been calibrated on a large codebase. Turn one on with `:extra-rules` (added to the
   defaults) or by listing it in `:rules`.

     :reader-callers — formal-model rule (RA) applied to DATA-reached readers too. By default
            the callers of a reader named through a keyword are not expanded (the bounded
            closure the recall frontier discloses): if `R` reads a perturbed `K` and hands the
            value to its caller `C`, which persists it, the cascade stops at `R`. With this
            rule `C` (and its callers) are stale, and — under `:stale-producers` — re-derive.
            F5 still stops the walk at `def` registries. The trust-list stays NON-RETRACTING:
            a caller named this way is kept even when the keyword that reached `R` is trusted.
     :wire-writes — CLIENT -> SERVER params are supply. Sinks tagged `:wire? true` (Fulcro
            `transact!`) count as write sinks, so a client var that sends `{:invoice/note …}`
            in a mutation is a writer of those keywords and the server code reading them is
            named. Applied where the sink registry is loaded (`blast-radius.cli`), not here.
     :reader-pass-down — rule `:pass-down-supply` applied to DATA-reached readers too: a
            reader of a perturbed keyword that hands the value to a writer supplies that
            writer's keywords. Off by default for the same reason `:reader-callers` is: it
            lets the cascade re-inject through every reader that sits near a writer.
     :declared-body-reads — a DECLARATION also consumes what its body reads. By default a
            resolver / mutation consumes only its declared input (§29: the declaration is the
            complete data-layer statement, which holds for generated and thin resolvers). A
            hand-written resolver that pulls `:invoice/total` and derives `:invoice/balance`
            from it is then not a reader of `:invoice/total`, and the consumers of
            `:invoice/balance` are not reached from a change to the writer of the total. With
            this rule the keywords its body reads (and destructures) are consumed too, and —
            being a producer — it re-derives its declared outputs when one is perturbed.
            Applied where the attribute graph is built (`blast-radius.cli`)."
  #{:reader-callers :wire-writes :reader-pass-down :declared-body-reads})

(defn structural-nondomain?
  "F1: true when keyword `k` belongs to a family that never mediates domain data coupling
   (§7 lever 1) — Datomic structural keys (`:db/*`, `:db.*`), Fulcro client-local UI state
   (`:ui/*`, `:ui.*`), Pathom's own configuration keys (`:com.wsscode.pathom*/…`), or a
   clj-kondo synthetic/alias keyword (namespace contains `?`, e.g.
   `:??_uism_??/asm-id`). Only the NAMESPACE is tested for `?`, so domain predicate attrs like
   `:payroll-employee/normal-salary?` (real namespace, name ends in `?`) are NOT excluded."
  [k]
  (let [ns (namespace k)]
    (boolean
     (and ns
          (or (= ns "db") (str/starts-with? ns "db.")
              (= ns "ui") (str/starts-with? ns "ui.")
              ;; `::pco/output`, `::pc/input` …: the config keys of a declaration
              (str/starts-with? ns "com.wsscode.pathom")
              (str/includes? ns "?"))))))

(defn low-signal-supply?
  "F3: true when keyword `k` is an IDENTITY or OWNERSHIP attribute per the T1 `dictionary`
   signal-class (§27.3) — a stable lookup/tenancy key. Such keys do not re-fan-out from a
   re-derived intermediate source (the hub-saturation driver). Seeds are exempt."
  [k dictionary]
  (contains? #{:identity :ownership} (get-in dictionary [:keywords k :class] :specific)))

(defn produced-keywords
  "Returns the set of keywords `io-profile` produces (supply side, §10/§24). The supply set is
   `:writes` ∪ `:declared-outputs` ∪ `:outputs`, except under F2 (`:f2` ∈ `fixes`) where the
   SYNTACTIC `:outputs` (co-occurrence in a body) are dropped — only DECLARED outputs
   (`:declared-outputs`, declaration-primary §29) and inferred `:writes` (§21) count.

   NOTE the two output keys are DISTINCT (the §24 fix): a declared var keeps BOTH its declared
   set and its syntactic set, and F2 trims only the syntactic one. Callers apply F2 to cascade
   RE-DERIVATION but NOT to seeds (`fixpoint-reach`), so a seed keeps its full constructed
   output set (recall) while the cascade propagates only declared/written keywords."
  ([io-profile] (produced-keywords io-profile default-fixes))
  ([io-profile fixes]
   (let [decl (:declared-outputs io-profile)
         syn  (:outputs io-profile)
         outs (if (contains? fixes :f2) (set decl) (into (set decl) syn))]
     (into (set (:writes io-profile)) outs))))

(defn source?
  "Returns whether `io-profile` carries the T4 `:source?` flag (§21.1: it calls a `:source?`
   READ sink, or a plugin declared it). This is the READ-inference notion of a source; it gates
   edge (B) only when rule `:write-path-supply` is ablated (the legacy gate) — see
   `producer?` / `write-coupled?` for the §10 supply side."
  [io-profile]
  (boolean (:source? io-profile)))

(defn producer?
  "Returns whether a REACHED (non-seed) var with `io-profile` re-derives supply (§10/§23.4):
   it DECLARES output (resolver/mutation/`defattr`, `:declared-outputs`) or DIRECTLY calls a
   write sink (`:writer?`). What it re-derives is `produced-keywords` under F2 — its declared
   outputs and inferred `:writes`, never bare co-occurrence."
  [io-profile]
  (boolean (or (seq (:declared-outputs io-profile)) (:writer? io-profile))))

(defn write-coupled?
  "Returns whether a changed SEED var is on the SUPPLY side of edge (B) (§10): the keywords it
   constructs may reach a write sink or the wire. True when the seed

     * forward-reaches a write sink (`:write-path?` — data flows DOWN through its callees), or
     * is itself a `producer?`, or
     * has an edge-(A) stale caller that is a `producer?` (data flows UP through its return
       value into a caller that persists/declares it — the tx-data builder / resolver helper), or
     * `hands-up?` — a nearby caller hands values to a writer (rule `:builder-supply`,
       `caller-writers`): the builder whose caller does not write itself.

   `stale-profiles` are the io-profiles of the seed's transitive (edge-A) callers. A seed that
   is none of these is a PURE READER for this change: it keeps edge (A) but has NO data blast
   (the §10 prune / §27.4 pattern-var case)."
  ([io-profile stale-profiles] (write-coupled? io-profile stale-profiles false))
  ([io-profile stale-profiles hands-up?]
   (boolean (or (:write-path? io-profile)
                (producer? io-profile)
                hands-up?
                (some producer? stale-profiles)))))

(defn consumers-of
  "Returns the set of var-syms that READ keyword `k` according to the `attribute-graph`
   (its `:consumers` entry, the reader join §28). Empty when `k` has no recorded reader."
  [attribute-graph k]
  (get-in attribute-graph [k :consumers] #{}))

(def ^:private all-langs #{:clj :cljs})

(defn persisting-writer?
  "True when a `:writer?` profile persists data this project reads back: not an EGRESS-only
   writer (every write sink an outbound transport: HTTP, a queue — marked by
   `blast-radius.cli`) and not a writer only of shared state (a counter atom). Egress writers
   are never pass-down writers; a state-only writer is handed only its state keys."
  [p]
  (boolean (and (:writer? p) (not (:egress-only? p)) (not (:state-only-writer? p))
                (not (str/ends-with? (str (:file p)) ".cljs")))))

(defn dynamic-state-key?
  "True for the shared-state key of an earmuffed dynamic var (`:state.app.ctx/*request*`). The
   value a writer binds is its own context, so it is never supply PASSED DOWN to it by a caller."
  [k]
  (boolean (and (keyword? k) (some-> (namespace k) (str/starts-with? "state."))
                (re-matches #"\*.+\*" (name k)))))

(defn var-langs
  "The platforms var `v` runs on, from its file: `.clj` the JVM, `.cljs` the browser, anything
   else (`.cljc`, a namespace node without a file) both."
  [io-profiles v]
  (let [f (str (get-in io-profiles [v :file]))]
    (cond (str/ends-with? f ".cljs") #{:cljs}
          (str/ends-with? f ".clj")  #{:clj}
          :else                      all-langs)))

(defn edge-langs
  "The platforms on which `caller` really calls `callee` in `call-graph` (`:edge-langs`, built
   by `blast-radius.cli/edge-facts`). A dispatch edge is a call on none. nil when the graph
   carries no platform facts (a hand-built graph): every edge is then a call."
  [call-graph caller callee]
  (cond (contains? (:dispatch-pairs call-graph) [caller callee]) #{}
        (:edge-langs call-graph) (get-in call-graph [:edge-langs [caller callee]] all-langs)))

(defn boundary-of
  "The boundary the edge `caller -> callee` crosses, or nil: `:dispatch` (a multimethod or
   protocol dispatching to an implementation), `:reference` (a component or mutation named, not
   invoked) or `:message` (a mutation invoked in the browser, which sends it to the server)."
  [call-graph caller callee]
  (if (contains? (:dispatch-pairs call-graph) [caller callee])
    :dispatch
    (get-in call-graph [:boundary [caller callee]])))

(defn value-edge?
  "True when `caller` can hand a value to `callee`: the edge is a real call on some platform. A
   reference, a browser-side message or a dispatch hands nothing down."
  [call-graph caller callee]
  (let [ls (edge-langs call-graph caller callee)]
    (or (nil? ls) (boolean (seq ls)))))

(defn- browser-only?
  "True when profile `p` is defined in a `.cljs` file: it runs only in the browser."
  [p]
  (str/ends-with? (str (:file p)) ".cljs"))

(defn carry-langs
  "The platforms on which caller `c` becomes stale from callee `v`, stale on `v-langs`: the
   edge's real-call platforms that `v` is stale on, and — when `v` itself changed (`seed?`) —
   every platform of `c` across a boundary, so a direct change still reaches what names it.
   Empty means the edge does not carry the change."
  [call-graph io-profiles c v v-langs seed?]
  (let [ls (edge-langs call-graph c v)]
    (if (nil? ls)
      (var-langs io-profiles c)
      (set/intersection (cond-> (set/intersection v-langs ls)
                          (and seed? (boundary-of call-graph c v)) (into all-langs))
                        (var-langs io-profiles c)))))

(defn producers-of
  "Returns the set of var-syms that PRODUCE keyword `k` according to the `attribute-graph`
   (its `:producers` entry)."
  [attribute-graph k]
  (get-in attribute-graph [k :producers] #{}))

(defn gated-transitive-callers
  "Transitive callers of `seeds` over `call-graph`'s `:call-in`, where call-staleness does NOT
   propagate THROUGH an intermediate var in `gate-vars` (F5: `def` data registries/constants —
   referencing one is a data dependency, edge B, not a behavioral call). A gated var IS included
   when reached, but its own callers are not enqueued. `seeds` always expand (a changed
   registry's direct consumers are kept). Returns the reached set (including seeds; the caller
   removes seeds as usual)."
  [call-graph seeds gate-vars]
  (let [call-in  (:call-in call-graph)
        seed-set (set seeds)]
    (loop [frontier (vec seeds), seen #{}]
      (if-let [v (peek frontier)]
        (let [frontier (pop frontier)]
          (if (contains? seen v)
            (recur frontier seen)
            (let [seen'   (conj seen v)
                  expand? (or (contains? seed-set v) (not (contains? gate-vars v)))
                  callers (when expand? (filter #(value-edge? call-graph % v) (get call-in v)))]
              (recur (into frontier (remove seen') callers) seen'))))
        seen))))

(defn writers-near
  "Returns `[[first-hop writer] …]`: the direct writers (`:writer?`) var `v` forward-reaches
   over `call-graph`'s `:call-out` within `depth` hops, each with the direct callee of `v` the
   path starts with. Vars in `gates` (`def` data registries) are neither writers nor walked
   through: a value is passed to a function, not to data."
  [call-graph io-profiles v depth gates]
  (let [call-out (:call-out call-graph)
        step     (fn [x] (remove #(or (= v %) (contains? gates %) (not (value-edge? call-graph x %)))
                                 (get call-out x)))]
    (for [hop (if (pos? depth) (step v) [])
          w   (loop [frontier #{hop}, seen #{hop}, d 1]
                (let [nxt (into #{} (comp (mapcat step) (remove seen)) frontier)]
                  (if (or (>= d depth) (empty? nxt))
                    seen
                    (recur nxt (into seen nxt) (inc d)))))
          :when (let [p (get io-profiles w)] (and (:writer? p) (not (:egress-only? p))))]
      [hop w])))

(defn caller-writers
  "Returns `{caller #{writer}}` — the callers of var `v` within `depth` hops up `call-graph`'s
   `:call-in` that hand values to a direct writer within `depth` hops down (`writers-near`).
   Rule `:builder-supply`: what `v` returns to such a caller may be what that writer stores.
   Callers in `gates` are not walked through."
  [call-graph io-profiles v depth gates]
  (let [call-in (:call-in call-graph)
        up      (fn [x] (remove #(or (= v %) (not (value-edge? call-graph % x))) (get call-in x)))
        callers (loop [frontier #{v}, seen #{}, d 0]
                  (let [nxt (into #{} (comp (remove #(and (not= v %) (contains? gates %)))
                                            (mapcat up) (remove seen))
                                  frontier)]
                    (if (or (>= d depth) (empty? nxt))
                      seen
                      (recur nxt (into seen nxt) (inc d)))))]
    (into {}
          (keep (fn [c]
                  (when-let [ws (seq (filter #(persisting-writer? (get io-profiles %))
                                             (map second (writers-near call-graph io-profiles c depth gates))))]
                    [c (set ws)])))
          callers)))

(defn pass-down-keys
  "Returns `{kw {:writers #{var} :through #{callee} :builders #{var}}}` — the keywords var
   `v` supplies by PASSING VALUES DOWN (rule `:pass-down-supply`) to the direct writers
   (`:writer?`) it forward-reaches over `call-graph`'s `:call-out` within `depth` hops:

     * the keywords each such writer CONSTRUCTS in its own body (`outputs-of` its profile) —
       `v` computes the value, the writer names the attribute;
     * the keywords a callee BETWEEN `v` and such a writer constructs (`:builders`) — `v`
       hands the value to a function that names the attribute and has a writer store it; and
     * when `own?`, the keywords `v` constructs itself — `v` names the attribute and hands
       the map to a writer that stores whatever it is given (a project facade over the
       database library).

   Only LITERAL construction counts on either side: a writer's inferred `:writes` are the
   union of what all its callers construct, which for a shared facade is everything.
   `:writers` are the writers reached, `:through` the direct callee(s) of `v` the paths start
   with. Vars in `gates` (`def` data registries) are neither writers nor walked through: a
   value is passed to a function, not to data."
  [call-graph io-profiles v depth gates outputs-of own?]
  (let [add      (fn [acc k w hop]
                   (-> acc
                       (update-in [k :writers] (fnil conj #{}) w)
                       (update-in [k :through] (fnil conj #{}) hop)))
        reached  (writers-near call-graph io-profiles v depth gates)
        mine     (when own? (outputs-of (get io-profiles v)))
        call-out (:call-out call-graph)
        step     (fn [x] (remove #(or (= v %) (contains? gates %) (not (value-edge? call-graph x %)))
                                 (get call-out x)))
        ;; [[first-hop builder writers] …]: a callee `d` hops from `v` that still has a writer
        ;; within the `depth - d` hops left
        between  (for [hop   (distinct (map first reached))
                       [x d] (loop [frontier #{hop}, seen {hop 1}, d 1]
                               (let [nxt (into #{} (comp (mapcat step) (remove seen)) frontier)]
                                 (if (or (>= (inc d) depth) (empty? nxt))
                                   seen
                                   (recur nxt (into seen (map (fn [x] [x (inc d)])) nxt) (inc d)))))
                       :let  [ws (into #{} (map second)
                                       (writers-near call-graph io-profiles x (- depth d) gates))]
                       :when (seq ws)]
                   [hop x ws])
        acc      (reduce (fn [acc [hop w]]
                           (as-> acc acc
                             (reduce #(add %1 %2 w hop) acc (outputs-of (get io-profiles w)))
                             (reduce #(add %1 %2 w hop) acc mine)))
                         {} reached)]
    (reduce (fn [acc [hop x ws]]
              (reduce (fn [acc k]
                        (-> (reduce #(add %1 k %2 hop) acc ws)
                            (update-in [k :builders] (fnil conj #{}) x)))
                      acc (outputs-of (get io-profiles x))))
            acc between)))

(defn- seed-supply
  "Returns the supply perturbation of one changed seed (§10 supply side, formal-model `ΔK`):
   `{:coupled? bool :supply #{kw} :appeared #{kw} :disappeared #{kw} :retained #{kw}
     :withheld #{kw}}`.

   `new-profile` is the seed's effective profile at the NEW ref (nil for a removed var);
   `old-profile` its profile at the OLD ref (nil when the old side was not analyzed, `{}` for an
   added var). `coupled?` is the seed's NEW-side supply gate. A seed keeps its full constructed
   set (`produced` is called without F2). `:supply` is what seeds edge (B): the new produced set
   when the seed is coupled, UNION the old produced set when the seed was coupled on either side
   — so a production that vanished still reaches its readers (`:disappeared`). `:withheld` is
   what an UNCOUPLED seed constructs but does not supply (the §10 pure-reader prune), kept so
   the prune is disclosed rather than silent."
  [new-profile old-profile coupled? produced]
  (let [old-known? (some? old-profile)
        old-coupled? (boolean (or coupled? (:coupled? old-profile)))
        new-ks   (if coupled? (produced new-profile) #{})
        old-raw  (if old-known? (produced old-profile) #{})
        old-ks   (if old-coupled? old-raw #{})]
    {:coupled?    (boolean (or coupled? (seq old-ks)))
     :supply      (into new-ks old-ks)
     :appeared    (if old-known? (set/difference new-ks old-raw) #{})
     :disappeared (set/difference old-ks new-ks)
     :retained    (if old-known? (set/intersection new-ks old-raw) new-ks)
     :withheld    (if coupled? #{} (produced new-profile))}))

(defn- seed-origins
  "Returns `{node #{seed}}`: for every node of the derivation graph, the changed seeds it is
   reachable from. Nodes are vars and perturbed keywords; `succ` maps a node to its successors
   (callee -> stale caller, producer -> keyword, keyword -> reader). Worklist propagation to a
   fixpoint, so shared/cyclic derivations attribute to EVERY originating seed."
  [seed-set succ]
  (loop [q       (into clojure.lang.PersistentQueue/EMPTY seed-set)
         origins (into {} (map (fn [s] [s #{s}])) seed-set)]
    (if-let [n (peek q)]
      (let [o (get origins n)
            [q' origins'] (reduce (fn [[q origins] m]
                                    (let [cur (get origins m #{})
                                          nu  (into cur o)]
                                      (if (= (count nu) (count cur))
                                        [q origins]
                                        [(conj q m) (assoc origins m nu)])))
                                  [(pop q) origins]
                                  (succ n))]
        (recur q' origins'))
      origins)))

(defn fixpoint-reach
  "Computes the TRANSITIVE LEAST FIXPOINT of the blast radius (§23 step 4) over call ∪ data
   edges, together with its DERIVATION (the witness of formal-model T2). Returns

     `{:reached #{var} :call-reached #{var} :via {var #{kw}} :perturbed #{kw}
       :hop {var n} :stale-via {var #{callee}} :kw-producers {kw #{var}} :kw-hop {kw n}
       :origins {var #{seed}}
       :seed-supply {seed {:coupled? :supply :appeared :disappeared :retained :withheld}}
       :passed-down {var {kw {:writers #{var} :through #{callee}}}}
       :built-for {var {kw {:writers #{var} :through #{caller}}}}}`

   where `:reached` is every affected var (excluding the seeds themselves unless re-reached from
   ANOTHER node), `:call-reached` is the subset reached by a CALL edge (so trust-listing a
   connecting keyword can never drop a var that is also call-coupled, §7), `:via` records per
   reached var the connecting keyword(s) that pulled it in via a data edge, and `:perturbed` is
   the full set of perturbed supply keywords.

   The derivation keys make every candidate adjudicable and let the precision pass expand
   LAZILY (ask at hop n before hop n+1, §11.1): `:hop` is the derivation depth (1 = directly
   coupled to a change; a keyword costs no hop), `:stale-via` the reached/changed callee(s) a
   call-reached var is stale through, `:kw-producers` the var(s) that perturbed each keyword,
   and `:origins` the changed seed(s) each var is ultimately reachable from. `:hop` is
   PROVENANCE, not a ranking signal (§27.3).

   This computes the COMPLETE reach — it NEVER applies the trust-list (§7: name everything).
   Trust-list exclusion is applied downstream in `blast-radius`, against this complete set.

   Arguments:

     * `call-graph` - `{:call-in … :call-out …}` adjacency (call-graph tool).
     * `attribute-graph` - `{K {:producers :consumers …}}` (attribute-graph tool).
     * `io-profiles` - `{sym {:reads :writes :outputs :declared-outputs :writer? :write-path?
                              :source?}}` (effective I/O, §24).
     * `seeds` - the changed var-syms.

   One worklist drives both edges. A SEED expands its callers (edge A) and its `seed-supply`.
   A CALL-reached var keeps expanding callers and — rule `:stale-producers` — re-derives its
   supply when it is a `producer?`. A DATA-reached reader re-derives its supply when it is a
   `producer?` (the derived-data cascade, §22.1). Pure readers re-derive nothing, so the cascade
   depth is bounded by derivation layers, not fan-out. Callers of DATA-reached readers are NOT
   expanded (formal-model rule RA is applied to seeds and their callers only) — a bounded
   closure that is disclosed on the recall frontier — unless the optional rule
   `:reader-callers` is on; what that adds is returned as `:reader-callers`. Under rule
   `:pass-down-supply` a seed and every stale caller also supply the keywords of the writers
   they hand values to (`pass-down-keys`), returned per var as `:passed-down`. Under rule
   `:builder-supply` a seed whose nearby caller hands values to a writer is write-coupled, and
   a stale caller in that position supplies what it constructs (`caller-writers`), returned
   per var as `:built-for`.

   `opts`:
     * `:dictionary` (T1, for F3 class lookup), `:fixes` (subset of `default-fixes`),
     * `:rules` (subset of `default-rules`),
     * `:declarative-seeds` (`#{sym}`, F4 — excluded from edge-A),
     * `:gate-vars` (`#{sym}`, F5 — `def` data registries that don't propagate edge-A),
     * `:old-profiles` (`{seed profile}` at the OLD ref, each optionally `:coupled?`; `{}` for
       an added var; absent when unknown) — rule `:old-side-supply`,
     * `:pass-down-depth` (call hops rules `:pass-down-supply` and `:builder-supply` look
       ahead; default 2),
     * `:plumbing-keywords` (`#{kw}`, declared by the project) — infrastructure keywords
       (`:datomic/connection`, an audit tag) that nearly everything reads. A change that supplies
       one is NOT expanded to its readers: it is returned as `:plumbing` `{kw {:producers :hop}}`
       so the caller can report it as a HIGH-RISK change to reason about locally. Nothing is
       dropped silently: the keyword, who supplied it and its reader count are all reported.
     * `:presentation-prefixes` (vector of namespace prefixes, declared by the project) — UI
       namespaces. A reached var there consumes data and supplies none: it is still named as
       affected, but it does not re-derive, pass down or build supply, so a screen that merely
       calls a mutation does not fan the radius out through everything that mutation writes.
   Call edges carry platform and boundary facts when the graph has them (`:edge-langs`,
   `:boundary`, `:dispatch-pairs`, from `blast-radius.cli/edge-facts`). A caller becomes stale
   only on the platforms its call is real on (a JVM-only change does not make browser code
   stale through a `.cljc` var), and a boundary edge — a component or mutation named but not
   invoked, a browser-side mutation message, a multimethod/protocol dispatch — carries the
   change only from the var that changed. What was not followed is returned as `:cut`
   `{reason #{[caller callee]}}`. The value walks of `:pass-down-supply` / `:builder-supply`
   follow only real JVM calls.
     * `:library-namespaces` (set of namespace-name strings) — code namespaces outside the project. A keyword
       they qualify (`::form/delta` written in RAD) is a framework's envelope key, read
       generically; F1 does not count it as supply.
     * `:sink-vars` (`#{sym}`) — the registered I/O sinks. Reached, a sink re-derives nothing:
       a facade writes what its callers hand it, which their own supply covers. A var that
       runs only in the browser re-derives only client `:state.*` keys: it persists nothing.
     * `:hub-threshold` (integer, opt-in) — the same treatment for ANY keyword read from at
       least that many files, so a cascade through `:party/identification` stops being
       enumerated without every such keyword being declared by hand.
   F1/F2 narrow each var's produced set; F3 bars identity/ownership re-injection in the cascade;
   F4 drops declarative seeds from the call closure; F5 stops call-staleness at `def` registries."
  ([call-graph attribute-graph io-profiles seeds]
   (fixpoint-reach call-graph attribute-graph io-profiles seeds {}))
  ([call-graph attribute-graph io-profiles seeds
    {:keys [dictionary fixes rules declarative-seeds gate-vars old-profiles pass-down-depth
            plumbing-keywords hub-threshold presentation-prefixes library-namespaces sink-vars]
     :or   {dictionary {} fixes default-fixes rules default-rules declarative-seeds #{}
            gate-vars #{} old-profiles {} pass-down-depth 2 plumbing-keywords #{}
            library-namespaces #{} sink-vars #{}}}]
   (let [seed-set    (set seeds)
         plumbing    (set plumbing-keywords)
         ;; a keyword is a hub when declared plumbing, or (opt-in) read from >= `hub-threshold` files
         reader-files (memoize (fn [k] (count (into #{} (keep #(get-in io-profiles [% :file]))
                                                   (consumers-of attribute-graph k)))))
         ;; a REACHED (non-seed) var in a presentation namespace consumes data; it re-derives no
         ;; supply (no re-derivation, pass-down or builder), though a changed one still seeds.
         present?    (fn [v] (and (seq presentation-prefixes) (not (contains? seed-set v))
                                  (let [n (namespace v)]
                                    (boolean (and n (some #(str/starts-with? (str n ".") %) presentation-prefixes))))))
         hub?        (fn [k] (or (contains? plumbing k)
                                 (and hub-threshold (>= (reader-files k) hub-threshold))))
         call-in     (:call-in call-graph)
         role-rule?  (contains? rules :write-path-supply)
         stale-rule? (contains? rules :stale-producers)
         old-rule?   (contains? rules :old-side-supply)
         rcall-rule? (contains? rules :reader-callers)
         pass-rule?  (and (contains? rules :pass-down-supply) (pos? pass-down-depth))
         rpass-rule? (and pass-rule? (contains? rules :reader-pass-down))
         build-rule? (and (contains? rules :builder-supply) (pos? pass-down-depth))
         side-rule?  (or pass-rule? build-rule?)
         ;; F4: declarative seeds couple via the DATA edge only — exclude them from edge-(A)
         ;; call-staleness (their var is referenced as data, e.g. registry membership, §29).
         call-seeds  (if (contains? fixes :f4) (set/difference seed-set (set declarative-seeds)) seed-set)
         ;; F5: call-staleness does not propagate through `def` data registries (gate-vars).
         gates       (if (contains? fixes :f5) (set gate-vars) #{})
         ;; F1, plus keywords namespaced by a LIBRARY code namespace (`::form/delta` is
         ;; `:com.fulcrologic.rad.form/delta`): a framework's envelope keys, read generically
         library-kw? (fn [k] (contains? library-namespaces (namespace k)))
         f1          (fn [ks] (cond->> ks (contains? fixes :f1) (into #{} (remove #(or (structural-nondomain? %) (library-kw? %))))))
         supplies?   (if role-rule? producer? source?)
         ;; SEED supply is high-recall: a seed produces what it CONSTRUCTS (full syntactic
         ;; `:outputs` included — F2 is NOT applied to seeds). F2 + F3 apply ONLY to
         ;; RE-DERIVATION, which is where unchecked syntactic-output / identity re-injection
         ;; saturates the frontier.
         seed-fixes  (disj fixes :f2)
         produced    (fn [p] (f1 (produced-keywords p seed-fixes)))
         ;; rule `:builder-supply`: the nearby callers of `v` that hand values to a writer
         handed-up   (fn [v]
                       (when build-rule?
                         (caller-writers call-graph io-profiles v pass-down-depth gates)))
         coupled?    (fn [s]
                       (let [p (get io-profiles s)]
                         (if role-rule?
                           (write-coupled?
                            p
                            (when (contains? call-seeds s)
                              (eduction (remove #{s}) (map io-profiles)
                                        (gated-transitive-callers call-graph [s] gates)))
                            (boolean (and (contains? call-seeds s) (seq (handed-up s)))))
                           (source? p))))
         ;; a seed coupled ONLY because a caller DECLARES output (a resolver: no write path of
         ;; its own, no writer above it) reaches readers only through what that caller
         ;; declares; the rest of what it builds goes into arguments, not the output
         declared-only (fn [s]
                         (let [p (get io-profiles s)]
                           (when (and role-rule? (contains? call-seeds s)
                                      (not (:write-path? p)) (not (producer? p)) (empty? (handed-up s)))
                             (let [ps (into [] (comp (remove #{s}) (map io-profiles) (filter producer?))
                                            (gated-transitive-callers call-graph [s] gates))]
                               (when (and (seq ps) (every? #(and (seq (:declared-outputs %)) (not (:writer? %))) ps))
                                 (into #{} (mapcat :declared-outputs) ps))))))
         seed-info   (into {}
                           (map (fn [s]
                                  (let [allowed  (declared-only s)
                                        produced (if allowed
                                                   (fn [p] (into #{} (filter allowed) (produced p)))
                                                   produced)]
                                    [s (seed-supply (get io-profiles s)
                                                    (when old-rule? (get old-profiles s))
                                                    (coupled? s) produced)])))
                           seed-set)
         low-signal  (fn [ks] (cond->> ks
                                (contains? fixes :f3) (into #{} (remove #(low-signal-supply? % dictionary)))))
         rederive    (fn [v]
                       (let [p (get io-profiles v)]
                         (cond
                           ;; a registered I/O sink (a facade) writes what its callers hand it;
                           ;; their own supply already covers that
                           (contains? sink-vars v) #{}
                           ;; posting to Slack, or bumping a counter atom, persists no domain key
                           (or (:egress-only? p) (:state-only-writer? p))
                           (low-signal (f1 (set (:state-writes p))))
                           (and (supplies? p) (not (present? v)) (not (:defines-keyword p)))
                           (cond->> (low-signal (f1 (produced-keywords p fixes)))
                             ;; browser code persists nothing: only its own client state
                             (= #{:cljs} (var-langs io-profiles v))
                             (into #{} (filter #(some-> (namespace %) (str/starts-with? "state.")))))
                           :else #{})))
         ;; pass-down: what the writers `v` hands values to construct, and — for a stale caller
         ;; (a seed already supplies its constructed set) — what `v` constructs for them. F3
         ;; bars identity/ownership keys for non-seeds, as in `rederive`.
         pass-down   (fn [v]
                       (when (and pass-rule? (not (present? v)))
                         (let [seed? (contains? seed-set v)
                               pd    (pass-down-keys call-graph io-profiles v pass-down-depth gates
                                                     ;; a writer only of state (a counter atom)
                                                     ;; is handed nothing it persists but the state
                                                     ;; and browser code persists only client state
                                                     #(f1 (set (if (or (:state-only-writer? %) (browser-only? %))
                                                                 (filter (fn [k] (some-> (namespace k) (str/starts-with? "state."))) (:outputs %))
                                                                 (:outputs %))))
                                                     (not seed?))
                               ;; a seed keeps what it constructs itself; of what its writers
                               ;; construct, identity/ownership keys (the entity a writer
                               ;; addresses, `[:company/id id]`) are barred as for any non-seed
                               own   (f1 (set (:outputs (get io-profiles v))))
                               ok    (if seed?
                                       (into (low-signal (set (keys pd))) (filter own) (keys pd))
                                       (low-signal (set (keys pd))))]
                           (select-keys pd (remove dynamic-state-key? ok)))))
         ;; builder: what a stale caller constructs for a caller that hands it to a writer (a
         ;; seed in that position is write-coupled and already supplies its constructed set).
         built-for   (fn [v]
                       (when-not (or (contains? seed-set v) (present? v))
                         (when-let [cw (seq (handed-up v))]
                           (let [ws (into #{} (mapcat val) cw)
                                 cs (into #{} (map key) cw)]
                             (into {}
                                   (map (fn [k] [k {:writers ws :through cs}]))
                                   (remove dynamic-state-key? (low-signal (f1 (set (:outputs (get io-profiles v)))))))))))
         min-hop     (fn [st v h] (update-in st [:hop v] (fnil min h) h))
         ;; `v` perturbs keywords `ks` at hop `h`: record the producer and reach every reader.
         perturb     (fn [q st v ks h]
                       (let [st     (reduce (fn [st k] (update-in st [:kw-producers k] (fnil conj #{}) v)) st ks)
                             new-ks (remove (:perturbed st) ks)
                             ;; plumbing keywords are recorded, never expanded to their readers
                             plumb  (filter hub? new-ks)
                             new-ks (remove hub? new-ks)
                             st     (reduce (fn [st k]
                                              (-> st
                                                  (update :perturbed conj k)
                                                  (update :plumbing conj k)
                                                  (assoc-in [:kw-hop k] h)))
                                            st plumb)
                             h'     (inc h)]
                         (reduce
                          (fn [[q st] k]
                            (let [rs (consumers-of attribute-graph k)]
                              [(into q
                                     (mapcat (fn [r]
                                               (cond-> [[:supply r h']]
                                                 (and rcall-rule? (not (contains? seed-set r)))
                                                 (conj [:rcall r h'])
                                                 rpass-rule?
                                                 (conj [:pass r h']))))
                                     rs)
                               (reduce (fn [st r]
                                         (-> st
                                             (update :readers conj r)
                                             (update-in [:via r] (fnil conj #{}) k)
                                             (min-hop r h')))
                                       (-> st (update :perturbed conj k) (assoc-in [:kw-hop k] h))
                                       rs)]))
                          [q st]
                          new-ks)))]
     (loop [q  (-> clojure.lang.PersistentQueue/EMPTY
                   (into (map (fn [s] [:supply s 0])) seed-set)
                   (into (map (fn [s] [:call s 0])) call-seeds)
                   (into (when side-rule? (map (fn [s] [:pass s 0]) seed-set))))
            st {:hop (zipmap seed-set (repeat 0)) :call-done #{} :supply-done #{} :pass-done #{}
                :call-reached #{} :reader-callers #{} :rcall-done #{}
                :readers #{} :via {} :stale-via {} :passed-down {} :built-for {}
                :perturbed #{} :plumbing #{} :kw-producers {} :kw-hop {}
                :stale-langs (into {} (map (fn [s] [s (var-langs io-profiles s)])) seed-set) :cut {}}]
       (if-let [[kind v h] (peek q)]
         (case kind
           ;; Edge (A): callers of a changed / stale var are stale. `:rcall` is the same edge
           ;; started from a DATA-reached reader (rule `:reader-callers`); what it reaches is
           ;; kept apart from the pure call closure of the seeds (`:call-reached`).
           (:call :rcall)
           (let [pure? (= kind :call)]
             (if (or (contains? (:call-done st) v)
                     (and (not pure?) (contains? (:rcall-done st) v)))
               (recur (pop q) st)
               (let [expand? (or (contains? call-seeds v) (not (contains? gates v)))
                     v-langs (get-in st [:stale-langs v] (var-langs io-profiles v))
                     ;; each candidate caller with the platforms it becomes stale on; an edge
                     ;; that carries none (a boundary past the change, or the wrong platform)
                     ;; is cut and disclosed
                     stepped (when expand?
                               (map (fn [c] [c (carry-langs call-graph io-profiles c v v-langs
                                                            (contains? seed-set v))])
                                    (cond->> (remove #{v} (get call-in v))
                                      (not pure?) (remove seed-set))))
                     callers (keep (fn [[c ls]] (when (seq ls) c)) stepped)
                     h'      (inc h)
                     st'     (reduce (fn [st [c ls]]
                                       (if (empty? ls)
                                         (update-in st [:cut (or (boundary-of call-graph c v) :platform)]
                                                    (fnil conj #{}) [c v])
                                         (let [old   (get-in st [:stale-langs c])
                                               grow? (and old (not (set/subset? ls old)))]
                                           (cond-> (-> st
                                                       (update (if pure? :call-reached :reader-callers) conj c)
                                                       (update-in [:stale-via c] (fnil conj #{}) v)
                                                       (update-in [:stale-langs c] (fnil into #{}) ls)
                                                       (min-hop c h'))
                                             ;; newly stale on another platform: expand it again
                                             grow? (update :call-done disj c)))))
                                     (update st (if pure? :call-done :rcall-done) conj v)
                                     stepped)
                     q'      (into (pop q)
                                   (mapcat (fn [c] (cond-> [[kind c h']]
                                                     stale-rule? (conj [:supply c h'])
                                                     side-rule?  (conj [:pass c h']))))
                                   callers)]
                 (recur q' st'))))
           ;; Edge (B): a seed's supply perturbation / a reached producer's re-derivation
           ;; reaches every reader of the keyword.
           :supply
           (if (contains? (:supply-done st) v)
             (recur (pop q) st)
             (let [ks       (if (contains? seed-set v) (:supply (seed-info v)) (rederive v))
                   [q' st'] (perturb (pop q) (update st :supply-done conj v) v ks h)]
               (recur q' st')))
           ;; Rule `:pass-down-supply`: a seed / stale caller supplies what the writers it hands
           ;; values to write. Rule `:builder-supply`: a stale caller supplies what it builds
           ;; for a caller that hands it to a writer.
           :pass
           (if (contains? (:pass-done st) v)
             (recur (pop q) st)
             (let [pd       (pass-down v)
                   bf       (built-for v)
                   st       (cond-> (update st :pass-done conj v)
                              (seq pd) (assoc-in [:passed-down v] pd)
                              (seq bf) (assoc-in [:built-for v] bf))
                   [q' st'] (perturb (pop q) st v (distinct (concat (keys pd) (keys bf))) h)]
               (recur q' st'))))
         (let [{:keys [call-reached reader-callers readers via stale-via perturbed kw-producers
                       kw-hop hop passed-down built-for cut] plumbed :plumbing} st
               ;; a seed whose ONLY witness is its own supply keyword(s) is not a downstream
               ;; candidate of itself.
               self-only? (fn [s] (and (not (contains? call-reached s))
                                       (every? #(= #{s} (get kw-producers %)) (get via s))))
               drop-seeds (into #{} (filter (fn [s] (or (not (contains? readers s)) (self-only? s)))) seed-set)
               call-succ  (reduce-kv (fn [m caller callees]
                                       (reduce (fn [m callee] (update m callee (fnil conj #{}) caller)) m callees))
                                     {} stale-via)
               kw-succ    (reduce-kv (fn [m k vs]
                                       (reduce (fn [m v] (update m v (fnil conj #{}) k)) m vs))
                                     {} kw-producers)
               succ       (fn [n] (if (keyword? n)
                                    (consumers-of attribute-graph n)
                                    (concat (get call-succ n) (get kw-succ n))))]
           ;; reached = (call-reach ∪ data-readers) minus seeds NOT independently re-reached.
           {:reached      (reduce disj (-> call-reached (into readers) (into reader-callers)) drop-seeds)
            :call-reached (reduce disj call-reached drop-seeds)
            :reader-callers (reduce disj reader-callers (into call-reached readers))
            :via          via
            :perturbed    perturbed
            :hop          hop
            :stale-via    stale-via
            :kw-producers kw-producers
            :kw-hop       kw-hop
            :cut          cut
            :plumbing     (into (sorted-map)
                                (map (fn [k] [k {:producers (get kw-producers k) :hop (get kw-hop k)}]))
                                plumbed)
            :origins      (seed-origins seed-set succ)
            :seed-supply  seed-info
            :passed-down  passed-down
            :built-for    built-for}))))))

;; ---------------------------------------------------------------------------
;; Dependence (§33) — which named couplings carry a changed VALUE, which only an EFFECT.
;; ---------------------------------------------------------------------------

(defn value-reach
  "Returns `{:value-targets #{var} :value-keywords #{kw}}` — the part of a finished `reach`
   (`fixpoint-reach`'s result) through which a changed VALUE can actually flow, as far as each
   var's own source shows. The rest of the reach is coupled by EFFECT only: the changed code
   runs on that path, but nothing it computes arrives.

   `dep` is the per-var slicer, `(dep var cause) -> {:found? :keys :return :calls :literals}`
   or nil when the var cannot be sliced (see `blast-radius.slice/dependence`; `:calls` already
   resolved to var symbols, `:literals` the keywords written in the var's form). `cause` is
   `{:seed? bool :callees #{var} :keywords #{kw}}` — the var itself changed, the listed
   callees return a perturbed value, the listed keywords it reads are perturbed — or
   `{:params? true}` for a writer that is handed a perturbed argument.

   Rules, iterated to a fixpoint (everything unknown counts as flowing):

     * a changed var is value-affected; so is a reader of a value-perturbed keyword; so is a
       caller of a var whose return value is perturbed (it runs the changed code on its own
       path, whatever it does with the result); so is every direct caller of a changed var,
       even one that gets nothing back from it (a changed logging helper);
     * a var passes the perturbation UP to its callers when it reaches the var's return value;
     * a var value-perturbs a keyword it supplies when the slice reaches that keyword's
       written value, when the keyword is not written in the var's own form (nothing to
       slice), or when the perturbation reaches the return value opaquely and the keyword is a
       DECLARED output; a shared-state key when the perturbation is handed to the call that
       mutates or rebinds the state var; a keyword passed down to a writer (or a builder on
       the way to one) that constructs it, when the perturbation is handed to the callee the
       path starts with and the parameters of the function that constructs the keyword reach
       it."
  [{:keys [reached via stale-via kw-producers passed-down seed-supply]} io-profiles dep]
  (let [seeds    (set (keys seed-supply))
        vars     (into seeds reached)
        supplied (reduce-kv (fn [m k vs] (reduce (fn [m v] (update m v (fnil conj #{}) k)) m vs))
                            {} kw-producers)
        dep*     (memoize (fn [v cause] (dep v cause)))
        ;; `:state.<ns>/<var>` (shared-state key, §32.2) -> the state var
        state-var (fn [k]
                    (let [n (namespace k)]
                      (when (and n (str/starts-with? n "state."))
                        (symbol (subs n 6) (name k)))))
        unknown? (fn [d] (or (nil? d) (not (:found? d))))
        ;; does `w` (a writer, or a builder on the way to one), handed a perturbed argument,
        ;; put it under `k`? / is `k` not written in `w`'s own form at all (nothing to slice)?
        reaches? (fn [w k]
                   (let [d (dep* w {:params? true})]
                     (or (unknown? d) (contains? (:keys d) k))))
        absent?  (fn [w k]
                   (let [d (dep* w {:params? true})]
                     (and (not (unknown? d)) (not (contains? (:literals d) k)))))]
    (loop [vret #{} vkw #{} vaff seeds]
      (let [[vret' vkw' vaff']
            (reduce
             (fn [[vret' vkw' vaff'] v]
               (let [seed? (contains? seeds v)
                     cs    (into #{} (filter vret) (get stale-via v))
                     ks    (into #{} (filter vkw) (get via v))]
                 (if-not (or seed? (seq cs) (seq ks))
                   ;; a direct caller of changed code runs it, even when nothing comes back
                   [vret' vkw' (cond-> vaff' (some seeds (get stale-via v)) (conj v))]
                   (let [d      (dep* v {:seed? seed? :callees cs :keywords ks})
                         open?  (unknown? d)
                         flows? (or open? (seq (:keys d)) (:return d) (seq (:calls d)))
                         decl   (set (get-in io-profiles [v :declared-outputs]))
                         passed (get passed-down v)
                         own?   (fn [k]
                                  (or open?
                                      ;; shared state: the perturbation is handed to the call
                                      ;; that mutates / rebinds the state var
                                      (when-let [sv (state-var k)] (contains? (:calls d) sv))
                                      (contains? (:keys d) k)
                                      (and (not (contains? (:literals d) k)) (not (contains? passed k))
                                           (not (state-var k)))
                                      (and (= :opaque (:return d)) (contains? decl k))))
                         pass?  (fn [k]
                                  (when-let [{:keys [writers through builders]} (get passed k)]
                                    (let [ws (into (set writers) builders)]
                                      (and (not (contains? (:literals d) k))
                                           (or open? (some (:calls d) through))
                                           (or (some #(reaches? % k) ws)
                                               (every? #(absent? % k) ws))))))]
                     [(cond-> vret' (or open? (:return d)) (conj v))
                      (into vkw' (filter #(or (own? %) (pass? %))) (get supplied v))
                      (cond-> vaff' (or seed? (seq ks) (seq cs) flows?) (conj v))]))))
             [vret vkw vaff]
             vars)]
        (if (and (= vret vret') (= vkw vkw') (= vaff vaff'))
          {:value-targets vaff :value-keywords vkw}
          (recur vret' vkw' vaff'))))))

;; ---------------------------------------------------------------------------
;; Ranking (§23 step 6 / §27.3) — local signals only, NO graph distance.
;; ---------------------------------------------------------------------------

(defn delta-role-for
  "Returns the delta-role of the changed source var `seed` with respect to keyword `k`
   (§27.3): `:produces` when `seed` produces `k` (supply side), otherwise `:reads`.
   `io-profiles` is `{sym io-profile}`. Feeds ranking (ordering only, §7)."
  [io-profiles seed k]
  (if (contains? (produced-keywords (get io-profiles seed)) k)
    :produces
    :reads))

(def effect-rank-factor
  "Rank multiplier of an effect-only coupling (§33). Ordering only."
  0.25)

(defn rank-candidate
  "Returns `{:rank :rank-why}` for a candidate connected via `via-keywords` (the set of
   connecting keywords) with the given `delta-role`, scored against the `dictionary`
   (§23 step 6 / §27.3). The rank is a LOCAL signal — keyword signal-class + IDF
   specificity + delta-role — with NO graph distance.

   * Picks the highest-IDF (most specific) connecting keyword as the dominant signal.
   * `:removes`/`:adds` deltas (the change made a production of the connecting keyword
     DISAPPEAR / APPEAR — the §19 graph delta) are weighted above `:produces`/`:manages`
     (a surviving production whose var was edited), which are weighted above
     `:reads`/`:carries` (the keyword was only re-derived downstream).
   * Down-weights hub keywords (low IDF) automatically via the IDF term.
   * Pure call-edge candidates (no connecting keyword) get a small baseline rank.

   * An `:effect`-only coupling (`dependence`, §33: the slicer found no path by which a
     changed value arrives) is scaled down by `effect-rank-factor` — still named, sorted last.

   `:rank-why` exposes the dominant `:idf`, keyword `:class`, and `:delta-role` (and
   `:dependence` when the coupling is effect-only)."
  [{:keys [via-keywords delta-role dependence]} dictionary]
  (let [idf-of   (get dictionary :idf {})
        class-of (fn [k] (get-in dictionary [:keywords k :class] :specific))
        kws      (seq via-keywords)
        dominant (when kws (apply max-key #(get idf-of % 0.0) kws))
        idf      (if dominant (get idf-of dominant 0.0) 0.0)
        klass    (if dominant (class-of dominant) :call)
        role-w   (cond
                   (contains? #{:removes :adds} delta-role)      1.25
                   (contains? #{:produces :manages} delta-role)  1.0
                   :else                                         0.6)
        ;; squash IDF into a 0..1-ish multiplier; call-only candidates get a floor.
        idf-term (if dominant (/ idf (+ idf 4.0)) 0.15)
        effect?  (= :effect dependence)
        rank     (double (* role-w idf-term (if effect? effect-rank-factor 1.0)))]
    {:rank     rank
     :rank-why (cond-> {:class klass :delta-role (or delta-role :reads)}
                 dominant (assoc :idf idf :keyword dominant)
                 effect?  (assoc :dependence :effect))}))

;; ---------------------------------------------------------------------------
;; Recall frontier (§6.2/§25) — always present and non-empty.
;; ---------------------------------------------------------------------------

(def ^:private sink-families
  "The I/O families assumed covered when the caller supplies no measured sink registry (§25)."
  ["Datomic" "JDBC" "HTTP" "queue" "file I/O"])

(defn- listed
  "Returns `xs` rendered as a comma-separated string capped at `n` items (`… +k more`)."
  [n xs]
  (let [xs (vec xs)]
    (str (str/join ", " (take n xs))
         (when (> (count xs) n) (str " … +" (- (count xs) n) " more")))))

(defn recall-frontier
  "Returns the run's recall frontier (§6.2/§25) — a NON-EMPTY vector of the blind-spot
   classes this run could not see, plus the always-printed meta line declaring the stack
   assumed complete. `info` supplies run-specific disclosure; every key is optional and a
   missing MEASURED fact falls back to the generic class line:

     * `:dynamic-keywords`    - `{:total n :in-radius [{:file :row :var}]}`: the `(keyword …)`
                                construction sites in the analyzed tree, and those sitting inside
                                this change's seeds / reached vars (where to look by hand).
                                `blast-radius` derives it from `:dynamic-keyword-sites`.
     * `:sink-namespaces`     - the namespaces of the sink registry actually in force (§13), so
                                the completeness assumption names the real stack.
     * `:pure-reader-seeds`   - `[[seed n-keywords] …]` changed vars that construct keywords
                                but were NOT treated as supply (no write path, no declared
                                output, no producing caller — the §10 pure-reader prune). Named
                                because the prune is wrong for a runtime-DISPATCHED entry point
                                whose dispatcher persists/sends its result (§10 edge-A hole).
     * `:old-side-skipped`    - a reason string when the OLD ref could not be analyzed, so
                                supply-side disappearance (§10) is uncovered for this run.
     * `:trust-list-excluded` - count of couplings removed by the user's DECLARED trust-list
                                (§7 lever 2 — the only sanctioned removal).
     * `:trust-list-fired`    - the trust-list entries (keywords / vars / namespaces) that
                                actually matched ≥1 removed coupling, for full disclosure.
     * `:effect-only`         - `{:named n}` / `{:skipped n}`: couplings the dependence slice
                                (§33) labels effect-only, and whether `:effect-only :skip`
                                left them out.
     * `:ns-forms-changed`    - namespaces whose `ns` form changed (load effects not analyzed).
     * `:unparsed-vars`       - count of vars read through the keyword-index backstop.

   Per §6.2 a run that found nothing still prints what it could not look at, so the
   structural holes (dynamic keywords, opaque patterns without a consumer, stringly-typed
   sinks, the bounded closure) and the sink-registry-complete meta line are ALWAYS emitted.
   There is NO budget or class-suppression line — the named set is complete and the only
   removal is the user's explicit trust-list, disclosed here (§7)."
  [{:keys [trust-list-excluded trust-list-fired dynamic-keywords sink-namespaces old-side-skipped
           pure-reader-seeds reader-callers wire-sinks-off effect-only ns-forms-changed
           unparsed-vars high-risk wide-keywords wide-threshold presentation boundary-cuts]}]
  (cond-> [(if dynamic-keywords
             (let [{:keys [total in-radius]} dynamic-keywords]
               (str "dynamic keywords: " total " runtime `(keyword …)` construction site(s) in the "
                    "analyzed tree are not connected (§6/§21.5)"
                    (when (seq in-radius)
                      (str "; " (count in-radius) " inside this change's radius: "
                           (listed 10 (map (fn [{:keys [file row var]}] (str file ":" row " (" var ")"))
                                           in-radius))))))
             "dynamic keywords: runtime-constructed (keyword (str …)) sites not connected (§6/§21.5)")
           "opaque pattern + no in-repo consumer: source under-recovered (§21.5)"
           "nested tx-data: attrs written inside a map nested under a collection key may be missed in a non-declarative writer's supply (§21.5)"
           "stringly-typed / external payloads: queue/EDN/config-driven coupling not named (§6)"
           (if reader-callers
             (str "rule :reader-callers ON: " reader-callers " caller(s) of data-reached readers named as stale (formal-model RA); the trust-list does not retract them")
             "bounded closure: callers of DATA-reached readers are not expanded — a reader that hands a perturbed value to a caller which persists it severs the cascade there (formal-model RA is applied to changed vars and their callers only; opt in with rule :reader-callers)")
           (if (seq sink-namespaces)
             (str "coverage assumes the sink registry is complete for this project's I/O stack; registered: "
                  (listed 12 (sort (map str sink-namespaces))))
             (str "coverage assumes sinks.edn complete for: " (str/join " / " sink-families)))]
    (seq high-risk)
    (conj (str "HIGH RISK: " (count high-risk) " plumbing/hub keyword(s) (:plumbing-keywords, :hub-threshold) supplied by this "
               "change; their readers are NOT enumerated — reason about the change locally: "
               (listed 10 (map (fn [{:keys [keyword at readers reader-files declared?]}]
                                 (str keyword " at " (listed 3 (map str at))
                                      " (read by " readers " var(s) in " reader-files " file(s)"
                                      (when-not declared? ", hub by reader count") ")"))
                               high-risk))))
    (seq boundary-cuts)
    (conj (str "boundaries: " (reduce + (map (comp count val) boundary-cuts)) " call edge(s) not followed — "
               (str/join ", " (map (fn [[r es]] (str (count es) " " (name r))) (sort-by key boundary-cuts)))
               " (reference: a component/mutation named, not invoked; message: a mutation sent from the "
               "browser; dispatch: a multimethod/protocol reached through one implementation; platform: "
               "a call that does not run where the callee is stale). A changed var still crosses one boundary"))
    presentation
    (conj (str "presentation namespaces " (pr-str (:prefixes presentation)) ": " (:vars presentation)
               " reached var(s) there are named as affected but supply no keywords (:presentation-prefixes) — "
               "what they hand to a writer is not followed"))
    (seq wide-keywords)
    (conj (str "wide keywords: " (count wide-keywords) " perturbed keyword(s) are read by >= " wide-threshold
               " files each and fan the radius out; if they are infrastructure rather than domain data, "
               "declare them in :plumbing-keywords: "
               (listed 10 (map (fn [[k n]] (str k " (" n " files)")) wide-keywords))))
    (pos? (or wire-sinks-off 0))
    (conj (str "client->server params: " wire-sinks-off " wire sink(s) are registered but rule :wire-writes is off — "
               "keywords a client sends in a mutation/transaction are not supply for the server code reading them"))
    (pos? (or unparsed-vars 0))
    (conj (str "unread source: " unparsed-vars " var(s) could not be read positionally (defined inside "
               "another form, or sharing a row); every keyword in their row range is treated as a READ "
               "and none as supply (keyword-index backstop, §28)"))
    (seq ns-forms-changed)
    (conj (str "ns form changed in " (count ns-forms-changed) " namespace(s) (" (listed 6 (map str ns-forms-changed))
               "): what a changed :require / :import LOADS (side-effecting namespaces, multimethod and "
               "protocol extensions, data readers) is not analyzed — only the code that refers to it"))
    effect-only
    (conj (let [{:keys [named skipped]} effect-only]
            (if skipped
              (str "effect-only couplings: " skipped " coupling(s) the changed code can reach only by EFFECT "
                   "(no changed value flows there, §33) were left out by :effect-only :skip")
              (str "effect-only couplings: " named " named coupling(s) are reachable only by EFFECT — the "
                   "dependence slice (§33) found no path for a changed value; they are ranked last, "
                   "not removed (drop them with :effect-only :skip)"))))
    (seq pure-reader-seeds)
    (conj (str "pure-reader prune: " (count pure-reader-seeds) " changed var(s) construct keywords but "
               "are not write-coupled (no write path / declared output / producing caller), so they "
               "seed NO data edge — wrong only if one is a runtime-dispatched entry point whose "
               "result is persisted or sent by its dispatcher (§10): "
               (listed 10 (map (fn [[sym n]] (str sym " (" n " kw)")) pure-reader-seeds))))
    old-side-skipped
    (conj (str "supply-side disappearance NOT analyzed (" old-side-skipped ") — readers of a "
               "deleted writer/resolver's keywords are not named for this run (§10)"))
    (pos? (or trust-list-excluded 0))
    (conj (str "trust-list excluded " trust-list-excluded " (declared): "
               (str/join ", " (map str (sort-by str trust-list-fired))) " (§7)"))))

;; ---------------------------------------------------------------------------
;; Declared trust-list (§7 lever 2) — the ONLY sanctioned removal.
;; ---------------------------------------------------------------------------

(defn trusted-target?
  "True when var `sym` is excluded by the trust-list's `:vars` (exact match) or
   `:namespaces` (prefix on the var's namespace, or on the symbol itself for bare
   ns-fallback nodes that carry no namespace). Non-symbol targets (e.g. synthetic CUD
   dispatch nodes, §22.1) are never var/ns trust-listed."
  [sym {:keys [vars namespaces]}]
  (boolean
   (or (contains? (or vars #{}) sym)
       (when (symbol? sym)
         (let [ns-str (or (namespace sym) (str sym))]
           (some #(str/starts-with? ns-str %) (or namespaces #{})))))))

(defn- trusted-target-entry
  "Returns the trust-list entry (the var sym, or the matched namespace prefix as `ns/*`)
   that excluded `sym`, for recall-frontier disclosure."
  [sym {:keys [vars namespaces]}]
  (if (contains? (or vars #{}) sym)
    sym
    (let [ns-str (or (namespace sym) (str sym))]
      (str (some #(when (str/starts-with? ns-str %) %) namespaces) "/*"))))

(defn apply-trust-list
  "Applies the DECLARED `trust-list` (§7 lever 2 — the only sanctioned removal) to the
   COMPLETE reach `entries` (`[{:target sym :via-keywords #{kw}}]`). `call-reached` is the
   set of call-coupled vars: a keyword trust-list NEVER drops a var that is also call-coupled.
   Returns `{:kept [{:target :via-keywords}] :excluded n :fired #{entry}}`:

     * a target whose sym/namespace is trust-listed is removed (fires that `:vars`/`:namespaces`
       entry);
     * a trust-listed connecting keyword is removed from a target's `:via-keywords` (fires that
       keyword); if that empties a PURE-DATA target's via (and it is not call-coupled), the
       target is removed too.

   With an empty/nil `trust-list` every entry is kept unchanged and `:excluded` is 0 — the
   named set is COMPLETE by default (§7)."
  [entries trust-list call-reached]
  (let [kw-trusted? (or (:keywords trust-list) #{})]
    (reduce
     (fn [acc {:keys [target via-keywords] :as e}]
       (cond
         (trusted-target? target trust-list)
         (-> acc
             (update :excluded inc)
             (update :fired conj (trusted-target-entry target trust-list)))

         :else
         (let [trimmed (into #{} (remove kw-trusted?) via-keywords)
               dropped (into #{} (filter kw-trusted?) via-keywords)]
           (if (and (seq via-keywords) (empty? trimmed) (not (contains? call-reached target)))
             ;; pure data coupling solely through trusted keyword(s) -> remove the candidate
             (-> acc (update :excluded inc) (update :fired into dropped))
             ;; keep (trim trusted kws from the via display; still disclose any that fired)
             (-> acc
                 (update :kept conj (assoc e :via-keywords trimmed))
                 (update :fired into dropped))))))
     {:kept [] :excluded 0 :fired #{}}
     entries)))

;; ---------------------------------------------------------------------------
;; Candidate assembly (§27.1 — one unit per affected FILE).
;; ---------------------------------------------------------------------------

(defn- file-of
  "Returns the source file of var `sym` from `io-profiles` (its `:file`), or nil."
  [io-profiles sym]
  (get-in io-profiles [sym :file]))

(defn blast-radius
  "Computes the blast radius for a set of `changed` vars and emits the §23 candidate set,
   keyed to AFFECTED FILES (§27.1 — one review unit per file). Returns:

     `{:run {:refs :named-count :named-by-hop :trust-list-excluded :recall-frontier […]}
       :changes  [{:sym :file :status :line-range :write-coupled? :supply {…}} …]
       :keywords {K {:producers #{var} :hop n :delta :appeared|:disappeared|:retained}}
       :candidates [{:change [{…}] :file :rank
                     :affects [{:target-sym :file :via-keywords :stale-via :hop :rank :rank-why} …]} …]}`

   The named set is the COMPLETE transitive reach over call ∪ data edges (§7 — name
   everything). NOTHING is dropped for being unlikely: there is no budget truncation and no
   signal-class suppression. The ONLY removal is the user's DECLARED trust-list (§7 lever 2),
   applied by `apply-trust-list` and fully disclosed on the recall frontier. Ranking ORDERS
   the complete set for triage (`rank-candidate`); it never removes.

   PROVENANCE (§9 — what makes each candidate adjudicable): every affect carries the
   derivation that named it. `:via-keywords` are the connecting keywords, and top-level
   `:keywords` says who perturbed each one (`:producers`) and whether this change made that
   production appear, disappear, or merely edited its var (`:delta`). `:stale-via` are the
   changed/stale callee(s) a call-coupled target depends on. `:hop` is the derivation depth, so
   the precision pass can adjudicate hop n before spending on hop n+1 (§11.1). A candidate's
   `:change` lists only the changed vars its affects are actually reachable from, and
   `:changes` describes each changed var's supply perturbation once.

   Argument map keys:

     * `:changed`         - `[{:sym :file :line-range :status :diff}]` the changed vars (T2).
     * `:call-graph`      - `{:call-in :call-out}` call adjacency.
     * `:attribute-graph` - `{K {:producers :consumers}}` global producer/consumer graph.
     * `:inferred-io`     - `{sym io-profile}` effective per-var I/O (§24); used for the
                            data closure and delta-role.
     * `:io-profiles`     - alias accepted; same shape as `:inferred-io` (the merged
                            effective profiles). Falls back to `:inferred-io`.
     * `:dictionary`      - `{:idf :keywords :hub-keywords}` (T1) for RANKING (ordering only).
     * `:trust-list`      - optional `{:keywords #{kw} :vars #{sym} :namespaces #{\"prefix\"}}`
                            the user explicitly asserts unbreakable/out-of-scope (§7 lever 2).
                            Defaults to `{}` ⇒ the complete named set.
     * `:fixes`           - optional subset of `default-fixes` (§7-lever-1 structural false-edge
                            eliminations); defaults to ALL (`default-fixes`). Pass a subset
                            (e.g. `#{:f1}`) to ablate.
     * `:rules`           - optional subset of `default-rules` (supply-side role rules);
                            defaults to ALL.
     * `:declarative-seeds` - optional `#{sym}` subset of the changed seeds that are RAD/Fulcro
                            DECLARATIONS (defattr/defsc/…); under F4 these are excluded from
                            edge-(A) call-staleness (they couple via the §29 data edge).
     * `:gate-vars`        - optional `#{sym}` of `def` data-registry vars; under F5 edge-(A)
                            call-staleness does not propagate through them.
     * `:old-profiles`     - optional `{seed io-profile}` at the OLD ref (rule
                            `:old-side-supply`); see `fixpoint-reach`.
     * `:pass-down-depth`  - optional call-hop lookahead of rule `:pass-down-supply` (default 2).
     * `:dependence`       - optional per-var slicer `(fn [var cause])` (see `value-reach`). When
                            given, every affect and keyword carries `:dependence :value|:effect`
                            and effect-only couplings rank last.
     * `:effect-only`      - `:name` (default) keeps effect-only couplings in the named set;
                            `:skip` leaves them out (disclosed on the recall frontier).
     * `:frontier`         - optional measured recall-frontier facts for `recall-frontier`
                            (`:sink-namespaces`, `:old-side-skipped`), plus
                            `:dynamic-keyword-sites` `[{:file :row :var}]` — every `(keyword …)`
                            construction site in the analyzed tree; those inside this run's
                            seeds / named targets are listed.

   `:named-count` is the number of couplings in the emitted (complete) named set;
   `:trust-list-excluded` is the number removed ONLY by the trust-list."
  [{:keys [changed call-graph attribute-graph inferred-io io-profiles dictionary trust-list fixes
           rules declarative-seeds gate-vars old-profiles frontier pass-down-depth dependence
           effect-only plumbing-keywords hub-threshold wide-threshold presentation-prefixes
           library-namespaces sink-vars]
    :or {wide-threshold 40}}]
  (let [profiles  (or io-profiles inferred-io {})
        fixes     (or fixes default-fixes)
        rules     (or rules default-rules)
        seeds     (mapv :sym changed)
        {:keys [reached call-reached via hop stale-via kw-producers kw-hop origins seed-supply
                passed-down built-for plumbing cut]
         rcallers :reader-callers :as reach}
        (fixpoint-reach call-graph attribute-graph profiles seeds
                        {:dictionary dictionary :fixes fixes :rules rules
                         :declarative-seeds (or declarative-seeds #{}) :gate-vars (or gate-vars #{})
                         :old-profiles (or old-profiles {})
                         :pass-down-depth (if (some? pass-down-depth) pass-down-depth 2)
                         :plumbing-keywords (or plumbing-keywords #{})
                         :hub-threshold hub-threshold
                         :presentation-prefixes presentation-prefixes
                         :library-namespaces (or library-namespaces #{})
                         :sink-vars (or sink-vars #{})})
        ;; §33: which of the named couplings carry a changed value (nil = not sliced: all do).
        value     (when dependence (value-reach reach profiles dependence))
        dep-of    (fn [target]
                    (when value (if (contains? (:value-targets value) target) :value :effect)))
        ;; how the CHANGE perturbed each seed-supplied keyword (§19 graph delta). A keyword some
        ;; seed stopped producing outranks one a seed started producing, which outranks one whose
        ;; producer was merely edited.
        kw-delta  (reduce (fn [m kind]
                            (into m (map (fn [k] [k kind])) (mapcat kind (vals seed-supply))))
                          (into {} (map (fn [k] [k :passed-down]))
                                (mapcat #(keys (get passed-down %)) seeds))
                          [:retained :appeared :disappeared])
        ;; delta-role (ranking): what the change did to the connecting keyword(s); `:reads` when
        ;; no seed supplies them (the keyword was re-derived by a reached producer).
        role-of   (fn [via-keywords]
                    (let [kinds (into #{} (keep kw-delta) via-keywords)]
                      (cond (kinds :disappeared) :removes
                            (kinds :appeared)    :adds
                            (seq kinds)          :produces
                            :else                :reads)))
        ;; (1) COMPLETE reach as flat coupling entries — name everything (§7).
        entries   (mapv (fn [t] {:target t :via-keywords (get via t #{})}) reached)
        ;; (2) the ONLY removal: the user's declared trust-list (§7 lever 2).
        {:keys [kept excluded fired]} (apply-trust-list entries (or trust-list {}) (set call-reached))
        ;; (3) build ranked affects from the kept couplings (ranking = ordering only).
        affect-of (fn [{:keys [target via-keywords]}]
                    (let [dep     (dep-of target)
                          {:keys [rank rank-why]}
                          (rank-candidate {:via-keywords via-keywords :delta-role (role-of via-keywords)
                                           :dependence dep}
                                          dictionary)
                          callees (get stale-via target)]
                      (cond-> {:target-sym   target
                               :file         (file-of profiles target)
                               :via-keywords via-keywords
                               :hop          (get hop target)
                               :rank         rank
                               :rank-why     rank-why}
                        (seq callees) (assoc :stale-via callees)
                        dep           (assoc :dependence dep))))
        all       (mapv affect-of kept)
        effects   (count (filter #(= :effect (:dependence %)) all))
        skip?     (= :skip effect-only)
        affects   (if skip? (filterv #(not= :effect (:dependence %)) all) all)
        ;; A §27.1 candidate carries the changed var(s) its affects are REACHABLE FROM (the
        ;; derivation origins), so the judge is told which change to weigh against this file.
        ;; Only IDENTIFYING fields are embedded — per-var diff/signatures would duplicate across
        ;; every affected file; the supply perturbation is described once in `:changes`.
        slim       (fn [c] (select-keys c [:sym :file :status :line-range]))
        changed-by (into {} (map (juxt :sym identity)) (rseq (vec changed)))
        change-of  (fn [affects]
                     (let [syms (into (sorted-set-by #(compare (str %1) (str %2)))
                                      (mapcat #(get origins (:target-sym %)))
                                      affects)]
                       (mapv slim (if (seq syms) (keep changed-by syms) changed))))
        ;; Group affected vars by FILE (§27.1), rank within and across files (ordering only).
        candidates (->> (group-by :file affects)
                        (mapv (fn [[file vs]]
                                {:change  (change-of vs)
                                 :file    file
                                 :rank    (reduce max 0.0 (map :rank vs))
                                 :affects (vec (sort-by :rank > vs))}))
                        (sort-by :rank >)
                        vec)
        changes    (mapv (fn [{:keys [sym] :as c}]
                           (let [{:keys [coupled? appeared disappeared retained]} (get seed-supply sym)
                                 passed (get passed-down sym)
                                 supply (cond-> {}
                                          (seq appeared)    (assoc :appeared appeared)
                                          (seq disappeared) (assoc :disappeared disappeared)
                                          (seq retained)    (assoc :retained retained)
                                          (seq passed)      (assoc :passed-down
                                                                   (into (sorted-map)
                                                                         (map (fn [[k m]] [k (:writers m)]))
                                                                         passed)))]
                             (cond-> (assoc (slim c) :write-coupled? (boolean coupled?))
                               (seq supply) (assoc :supply supply))))
                         changed)
        dyn-sites  (:dynamic-keyword-sites frontier)
        radius     (into (set seeds) (map :target-sym) affects)
        ;; rule `:builder-supply`: keyword -> the writers a stale builder's caller hands it to
        built      (reduce (fn [m [_ ks]]
                             (reduce-kv (fn [m k {:keys [writers]}] (update m k (fnil into (sorted-set)) writers))
                                        m ks))
                           {} built-for)
        reader-files (fn [k] (into #{} (keep #(file-of profiles %)) (consumers-of attribute-graph k)))
        ;; HIGH RISK: a changed var supplies a declared plumbing keyword. Its readers are not
        ;; enumerated; the entry says where the change is and how much it could touch.
        high-risk  (into []
                         (map (fn [[k {:keys [producers hop]}]]
                                {:keyword      k
                                 :declared?    (contains? (set plumbing-keywords) k)
                                 :at           (vec (sort-by str producers))
                                 :hop          hop
                                 :readers      (count (consumers-of attribute-graph k))
                                 :reader-files (count (reader-files k))}))
                         plumbing)
        ;; perturbed keywords read by very many files: candidates for `:plumbing-keywords`
        wide       (->> (keys kw-producers)
                        (remove #(contains? plumbing %))
                        (keep (fn [k] (let [n (count (reader-files k))] (when (>= n wide-threshold) [k n]))))
                        (sort-by (juxt (comp - second) (comp str first)))
                        vec)
        keywords   (into (sorted-map)
                         (map (fn [[k producers]]
                                [k (cond-> {:producers producers :hop (get kw-hop k)}
                                     (contains? plumbing k) (assoc :high-risk true)
                                     (kw-delta k) (assoc :delta (kw-delta k))
                                     (built k)    (assoc :built-for (built k))
                                     value        (assoc :dependence
                                                         (if (contains? (:value-keywords value) k)
                                                           :value :effect)))]))
                         kw-producers)]
    {:run (cond->
           {:refs                (mapv str seeds)
           :named-count         (count affects)
           :named-by-hop        (into (sorted-map) (frequencies (map :hop affects)))
           :trust-list-excluded excluded
           :high-risk           high-risk
           :boundary-cuts       (into (sorted-map) (map (fn [[r es]] [r (count es)])) cut)
           :recall-frontier     (recall-frontier
                                 (cond-> (assoc (dissoc frontier :dynamic-keyword-sites)
                                                :reader-callers (when (contains? rules :reader-callers)
                                                                  (count rcallers))
                                                :trust-list-excluded excluded
                                                :trust-list-fired    fired
                                                :high-risk           high-risk
                                                :presentation        (when (seq presentation-prefixes)
                                                                       {:prefixes presentation-prefixes
                                                                        :vars     (count (filter (fn [v] (let [n (namespace v)] (and n (some #(str/starts-with? (str n ".") %) presentation-prefixes)))) reached))})
                                                :boundary-cuts       cut
                                                :wide-keywords       wide
                                                :wide-threshold      wide-threshold
                                                :effect-only (when (pos? effects)
                                                               (if skip? {:skipped effects} {:named effects}))
                                                :ns-forms-changed
                                                (into []
                                                      (comp (filter #(and (= :modified (:status %))
                                                                          (symbol? (:sym %))
                                                                          (namespace (:sym %))
                                                                          (= "ns" (name (:sym %)))))
                                                            (map #(symbol (namespace (:sym %))))
                                                            (distinct))
                                                      (sort-by (comp str :sym) changed))
                                                :pure-reader-seeds
                                                (into []
                                                      (keep (fn [s] (let [w (:withheld (get seed-supply s))]
                                                                      (when (seq w) [s (count w)]))))
                                                      (sort-by str (distinct seeds))))
                                   dyn-sites (assoc :dynamic-keywords
                                                    {:total     (count dyn-sites)
                                                     :in-radius (filterv (comp radius :var) dyn-sites)})))}
            value (assoc :named-by-dependence
                         (into (sorted-map) (frequencies (map :dependence affects)))))
     :changes    changes
     :keywords   keywords
     :candidates candidates}))
