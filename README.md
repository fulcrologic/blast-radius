# Blast Radius

**Static change-impact candidate generator for Clojure(Script).** Given a commit (or a pair of
refs), it names the code that change could affect — including **data-mediated coupling through
qualified keywords** that call-graph tools miss (a resolver that writes `:invoice/total`, a
form whose `fo/attributes` lists a changed attribute, a derived-data cascade into accounting).

It is **recall-first by design**: the static layer over-approximates and *names everything that
is genuinely coupled*; a downstream per-candidate LLM/human pass decides what actually breaks.
Output is keyed to **affected files** — one review unit per file.

Built for Fulcro / RAD + Datomic + Pathom apps (developed against `dataico`), but the core is a
general Clojure call-graph + qualified-keyword data-flow analysis.

## Why

Two functions can be tightly coupled with **no call edge between them**: one writes a Datomic
attribute, another reads it; a resolver produces an EQL key a client query consumes. Renaming or
changing the semantics of `:invoice/status` can break code in a different namespace, process, or
even across the client/server wire. Blast Radius models this as a **two-edge graph**:

- **Edge A — call staleness:** a caller may be stale when a callee it (transitively) depends on changes.
- **Edge B — data coupling:** when a changed var is a *source* of a keyword, every reader of that
  keyword is reached (supply/demand: only *sources* fan out, so pure readers don't explode).

The named set is the **complete** blast radius (the governing "name everything" rule, design §7);
the only sanctioned ways to shrink it are **structural false-edge elimination** and an explicit,
disclosed **trust-list** — never dropping a coupling for being "unlikely."

## Install

Requires `bb`, `java`, `clj-kondo`, and `git`. Install the launcher with
[bbin](https://github.com/babashka/bbin):

```bash
bbin install https://raw.githubusercontent.com/fulcrologic/blast-radius/main/bin/blast-radius.bb --as blast-radius
```

That's it — **no clone, no env vars, no config.** On first run the launcher downloads the engine
(a self-contained JVM jar) from the GitHub Release and caches it; every run after is plain
`java`. (If the release asset is ever unavailable it falls back to cloning + building from source,
which additionally needs the `clojure` CLI.) See [docs/USAGE.md](docs/USAGE.md) for optional
overrides.

## Usage

Run from the repo you want to analyze (config in its `.blast-radius.edn`):

```bash
blast-radius "$(git merge-base origin/main HEAD)..HEAD"     # a branch/PR vs its merge-base
blast-radius <commit>                                       # one commit (<commit>^..<commit>)
blast-radius v1.2.0..HEAD --out-file /tmp/br.edn --trust-keywords :db/id,:company/id
```

Writes `blast-radius.edn` — the complete ranked candidate set — and prints the affected-file
count plus the **recall frontier** (the blind spots this run could not see: dynamic keywords,
stringly-typed payloads, etc.).

Two companion commands work on top of that:

```bash
blast-radius review blast-radius.edn --verdicts verdicts.edn   # what to adjudicate next
blast-radius evaluate HEAD --commits 50                        # recall measured on git history
```

`review` takes the verdicts so far (`{my.ns/var :affected|:clear}`) and returns the candidates
worth judging next, lowest hop first, and the ones that became moot because everything they
were named through was judged `:clear`. `evaluate` replays past commits — seeding the radius
with one changed file and checking it names the other files of that commit — so a rule or fix
can be compared by the recall it buys and the radius it costs.

### Project config — `.blast-radius.edn`

```clojure
{:ns-prefixes   ["myapp."]                          ; call-graph project scoping
 :paths         ["src/main"]                        ; trees to analyze
 :base-clj-path "src/main/myapp/cud_table.clj"      ; optional dispatch table (synthetic edges)
 ;; teach it your project's own wrappers (all optional):
 :sink-ns-aliases    {myapp.db datomic.api}                       ; facade ns re-exporting an I/O lib
 :declaration-macros {myapp.pathom/defresolver :resolver}         ; wrapper macros, read by kind
 :component-macros   ["defscreen"]                                ; defsc-like macros
 :ownership-keywords #{:tenant/id}                                ; tenant identity
 :dispatch-edges     {myapp.events/on! myapp.events/emit!}        ; your registrar -> your dispatcher
 :state-mutators     ["update-cache!"]                            ; fns that mutate their 1st arg
 :definition-forms   #{myapp.schema/defattr-spec}                 ; (head :some/key …) defines the key
 :function-macros    ["defhandler"]                               ; macros shaped like defn
 :void-fns           #{myapp.log/audit!}                          ; called for effect: returns nothing
 :plumbing-keywords  #{:myapp/connection}                         ; infrastructure keys: reported HIGH RISK, readers not enumerated
 :hub-threshold      40                                           ; optional: any keyword read from >= 40 files gets the same treatment
 :boundaries         #{:platform :reference :message :dispatch}}  ; the default; see Boundaries below
;; :sinks-file optional — defaults to the bundled Datomic/JDBC/HTTP/queue registry.
```

Rather than write this by hand, open a session with your coding agent in the project and tell
it to follow [docs/agent-setup.md](docs/agent-setup.md).

An I/O boundary the tool does not know about is a silent recall hole: register facade
namespaces (or, when the fn names differ, the facade fns in your own sinks file).

Beyond calls and keywords, the radius follows the couplings plain Clojure creates by side
effect: a `defmethod` / `extend-type` / top-level registration is a unit of change the
dispatching function calls; an atom or dynamic var couples the code that mutates it to the
code that reads it; a function that computes a value and hands it to a writer supplies what
that writer persists, and so does a pure function that builds the map its caller stores.

### Boundaries: loose connections are not followed past the change

Some call edges cross a boundary that makes the connection loose. The radius carries a change
across one only from the var that actually changed, never transitively. The reason is visible
in the code, so this is not a budget on depth or fan-out:

- **platform** — a call is followed only on the platform it runs on. A JVM-only change does not
  make browser code stale through a `.cljc` var (clj-kondo records each `.cljc` usage per `:lang`).
- **reference** — a component (`defsc`, `defsc-form`, `defsc-report`, `defrouter`) or a mutation
  that is named but not invoked: a route target, a `:router-targets` entry, a modal class, a
  `:post-mutation` symbol. Composition is not a reference: a component inside `comp/get-query`,
  `comp/factory`, `comp/computed-factory`, `comp/get-initial-state` or `comp/get-ident` stays a call.
- **message** — a mutation invoked in the browser builds a transaction sent to the server; it does
  not run the mutation's server body.
- **dispatch** — a protocol or multimethod with two or more implementations, reached through one
  of them. A change to the implementation itself still reaches the interface's callers. A
  dispatcher with a single implementation is an indirect call, and a registry you declare in
  `:dispatch-edges` stays a call.

The value walks that decide what a caller supplies to a writer (pass-down, builder) follow only
real calls; browser code hands a writer only client state (an atom), never data it persists. A seed does not supply the identity key a writer merely addresses with
(`[:company/id id]` is a lookup ref, a read), the context a writer binds (`*request*`), or a
library's envelope keys (`::form/delta`). A seed coupled only because a calling resolver declares
output supplies only what that resolver declares. Datalog rule sets and `:where` clauses are
reads. A writer's inferred writes count, from each direct caller, only the keywords that caller
puts into what it hands the writer (its call's arguments, a local bound there, a form threaded into
it) — not every keyword it constructs elsewhere. The run prints how many call
edges each boundary cut. `:boundaries #{}` turns them off, and a subset ablates them one at a time.

## How it runs

The static analysis is taken at the tree **of the new ref** (faithful per-commit), materialized
read-only via `git archive`, linted by the native `clj-kondo` binary, and cached by **tree-SHA**.
On dataico (~3,800 files): **cold ≈80s, warm ≈16s** (analysis cache hit).

## Output

```clojure
{:run {:refs […] :named-count N :named-by-hop {1 n, 2 m} :named-by-dependence {:value n :effect m}
       :trust-list-excluded M :recall-frontier [...]}
 :changes  [{:sym … :file … :status :modified :write-coupled? true
             :supply {:appeared #{…} :disappeared #{…} :retained #{…} :passed-down {K #{writer}}}} …]
 :keywords {:invoice/total {:producers #{…} :hop 0 :delta :retained :dependence :value} …}
 :candidates [{:change [{…}] :file "…"
               :affects [{:target-sym … :file … :via-keywords #{…} :stale-via #{…} :hop 1
                          :dependence :value :rank … :rank-why {…}} …]}
              …]}
```

Each candidate is an affected file with its couplings and a local rank for triage (ranking
orders the set; it never removes). Every coupling carries **why it was named**, so a reviewer
or LLM can adjudicate it without re-deriving the graph:

- `:via-keywords` — the connecting keyword(s); top-level `:keywords` says who perturbed each
  one and whether this change made that production **appear**, **disappear**, or only edited it
  (and `:built-for` the writer(s), when a stale builder's caller hands it to them).
- `:stale-via` — for a call-coupled target, the changed/stale callee(s) it depends on.
- `:hop` — derivation depth (1 = directly coupled to a change). Adjudicate hop 1 first; a
  hop-2 coupling only matters if the hop-1 node it came through is really affected.
- `:dependence` — `:value` when a changed value can actually arrive at the target, as far as
  each var's source shows; `:effect` when the changed code merely runs on the path (a resolver
  that logs through a changed helper does not change what its readers see). Effect-only
  couplings stay named and are ranked last; `:effect-only :skip` leaves them out.
- a candidate's `:change` — only the changed vars that file is actually reachable from.

## Development

```bash
clojure -M:test      # unit tests + end-to-end recall scenarios (needs git and clj-kondo on PATH)

# run the engine from this checkout against another repo (no jar, no launcher):
clojure -M -m blast-radius.cli main..HEAD --repo-root /path/to/app
```

The `blast-radius` launcher runs the engine jar of the release it pins; to use it with a local
checkout set `BLAST_RADIUS_HOME` (and clear `~/.cache/blast-radius/<version>` once).

[`demo/`](demo/README.md) is a made-up invoicing app with one coupling of every kind the tool
follows, and a scenario per edit that says what the radius must name:

```bash
clojure -M:demo                    # every scenario, one line each
clojure -M:demo tx-data-builder    # one scenario: the edit, the radius, the checks
clojure -M:demo --sandbox /tmp/t   # leave the git repository behind to try your own edits
```

The end-to-end scenarios (`src/test/blast_radius/scenarios_test.clj`) build a small fixture app
in a throwaway git repo, commit one change at a time, and assert which vars the real pipeline
names and through which keyword — the recall benchmark of design §15.10. To measure a change
on a real codebase instead, run `blast-radius evaluate` there before and after (design §31.5).

## Documentation

- [design.md](design.md) — the full model and rationale (the source of truth for intent).
- [docs/USAGE.md](docs/USAGE.md) — install, flags, config, performance.
- [docs/agent-setup.md](docs/agent-setup.md) — hand this to a coding agent to have it write
  `.blast-radius.edn` for your project.
- [demo/README.md](demo/README.md) — the demo app: what each file couples, what each scenario shows.
- [formal-model.md](formal-model.md) — the soundness/minimality model.

## Status

Working end-to-end against dataico; recall-first with the over-approximation fixes verified
(the month's worst-case radii drop from a median ~1600 files to ~200, with cross-process and
derived-data couplings preserved).
