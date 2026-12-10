# Blast Radius — install & usage

Static change-impact candidate generator. Distributed as a **bbin-installed Babashka
launcher** that `exec`s a JVM with the right classpath: bb gives the easy install + fast CLI
startup; the JVM does the heavy build (native clj-kondo analysis + graph transforms), which is
several-fold faster than sci.

## Requirements

- `bb` (Babashka) — the launcher.
- `java` (a JVM) — runs the engine jar.
- `clj-kondo` native binary on PATH — the analysis engine.
- `git` — change detection + read-only tree materialization.
- `clojure` CLI — *optional*, only for the build-from-source fallback (if a release jar isn't available).

## Install (bbin)

```bash
bbin install https://raw.githubusercontent.com/fulcrologic/blast-radius/main/bin/blast-radius.bb --as blast-radius
```

That's it — **no clone, no env vars, no config.** On first run the launcher downloads the engine
jar from the GitHub Release into `~/.cache/blast-radius/<version>/` and caches it; every run after
is plain `java`. If the release asset is unavailable it automatically falls back to cloning the
repo at the release tag and building the jar (`clojure -T:build uber`).

### Optional overrides (none required)

- `$BLAST_RADIUS_JAR` — use this jar as-is (skip download/build).
- `$BLAST_RADIUS_HOME` — build the engine from this local checkout (for development).
- `$BLAST_RADIUS_JAR_URL` / `$BLAST_RADIUS_JAR_HEADER` — a custom/private asset URL + auth header.

## Build the engine jar (maintainers)

```bash
clojure -T:build uber        # -> target/blast-radius.jar (self-contained); attach to a GitHub Release
```

## Run (from the repo you want to analyze)

```bash
cd path/to/your-repo

# a PR / branch vs its merge-base:
blast-radius "$(git merge-base origin/main HEAD)..HEAD"

# a single commit (expands to <commit>^..<commit>):
blast-radius 1a2b3c4

# two explicit refs + options:
blast-radius v1.2.0..HEAD --out-file /tmp/br.edn --trust-keywords :db/id,:company/id
```

Writes `blast-radius.edn` (the COMPLETE named candidate set, §7) and prints the affected-file
count + recall frontier. Repo defaults to the current directory.

### Flags

- `--out-file PATH` — output EDN (default `blast-radius.edn`).
- `--repo-root DIR` — repo to analyze (default: CWD).
- `--paths a,b` — source subtrees to analyze (default `src/main`).
- `--ns-prefixes a.,b.` — call-graph project scoping (§27.2).
- `--trust-keywords :a/b,:c/d` / `--trust-vars ns/x,ns/y` / `--trust-namespaces a.b,c.d` —
  declared trust-list (§7 lever 2); every exclusion is disclosed on the recall frontier.
- `--cache-dir DIR` — analysis cache location (default `<repo>/.blast-radius`).
- `--kondo-bin PATH` — clj-kondo binary (default `clj-kondo`).
- `--cached-analysis PATH` — use a prebuilt analysis EDN (skip per-ref analysis).
- `--extra-rules reader-callers,wire-writes,reader-pass-down,declared-body-reads` — turn on
  opt-in rules (see below).
- `--effect-only name|skip` — keep (default) or leave out couplings the dependence slice finds
  effect-only.
- `--pass-down-depth N` — call hops rules `:pass-down-supply` / `:builder-supply` look for a writer
  (default 2; 0 turns them off).
- `--slicing false` — skip the dependence slice (no `:dependence` labels).

## Project config — `.blast-radius.edn`

To have a coding agent write this file for your project, point it at
[agent-setup.md](agent-setup.md): step-by-step instructions for surveying a codebase, choosing
each key from evidence, and checking the result.

Place at the repo root; merged under CLI flags. Keys mirror the flags:

```clojure
{:ns-prefixes   ["myapp."]
 :paths         ["src/main"]
 :base-clj-path "src/main/myapp/cud_table.clj"   ; optional CUD dispatch table (§22.1)
 :sinks-file    ".blast-radius/sinks.edn"}        ; optional; defaults to the bundled registry
```

Teach it your project's own wrappers (all optional; an unknown I/O boundary or declaration
macro is a silent recall hole):

```clojure
{:sink-ns-aliases    {myapp.db datomic.api}                 ; a namespace re-exporting an I/O library
                                                            ; under the SAME fn names
 :declaration-macros {myapp.pathom/defresolver :resolver    ; wrapper macros that keep the stock
                      myapp.pathom/defmutation :mutation    ; shape — :resolver | :mutation | :attribute
                      myapp.rad/defattr        :attribute}
 :component-macros   ["defscreen"]                          ; defsc-like macros (:query/:ident are reads)
 :ownership-keywords #{:tenant/id}                          ; tenant identity (default #{:company/id})
 :dispatch-edges     {myapp.events/on!                      ; registrar -> the fn that dispatches to
                      myapp.events/emit!}                   ; what is registered with it (both yours)
 :state-mutators     ["update-cache!"]                      ; project fns that mutate their FIRST argument
                                                            ; (beyond swap!/reset!/alter-var-root/…)
 :definition-forms   #{myapp.schema/defkey}                 ; (head :some/key …) DEFINES that key
                                                            ; (built in: clojure.spec.alpha/def)
 :function-macros    ["defhandler"]                         ; macros shaped like defn — the slice then
                                                            ; knows their last body form is the value
 :void-fns           #{myapp.log/audit!}}                   ; fns/macros called only for their effect
                                                            ; (built in: printing, tools.logging, timbre)
```

What these five teach it:

- **`:dispatch-edges`** — multimethods and protocols are followed automatically (a multimethod
  "calls" each `defmethod`, a protocol fn each implementation). A project's own registry is
  not: name the registering call and the dispatching fn, and a changed handler makes the
  dispatcher's callers stale. Both must be functions of the project (inside `:ns-prefixes`). A
  library's registry (re-frame) needs no entry: a namespaced event id already couples the code
  that dispatches it to the handler registered under it, by keyword.
- **`:state-mutators`** — an atom / ref / volatile / dynamic var held in a `def` couples its
  mutators to its readers under the key `:state.<ns>/<var>`. A var is recognized as state when
  something mutates it through a known mutator.
- **`:definition-forms`** — a changed spec names the users of its key; a changed writer of the
  key does not name the spec.
- **`:function-macros`** — without it, a top-level form the slicer does not recognize is opaque
  (everything in it counts as flowing into its value), which is safe and less precise.
- **`:void-fns`** — a call made for its effect returns nothing, so a log or metrics line in
  tail position is not taken for a returned value. Without it such a function's callers are
  labeled `:value` where `:effect` would do; nothing is lost either way.

A facade whose fn names differ from the library's goes in your own `:sinks-file` instead. Sink
entries take `:io`, `:source?`, `:pattern-arg` (the 0-based position of a pull/query pattern —
keywords in a literal pattern there are reads, never production) and `:wire?`.

Three further keys are for ablation/calibration:

```clojure
{:fixes #{:f1 :f2 :f3 :f4 :f5 :f6}                               ; false-edge eliminations (all on)
 :rules #{:write-path-supply :stale-producers :old-side-supply   ; supply-side role rules (all on)
          :state-supply :pass-down-supply :builder-supply}
 :extra-rules #{:reader-callers :wire-writes :reader-pass-down   ; opt-in rules (all OFF by default)
                :declared-body-reads}
 :pass-down-depth 2                                              ; hops :pass-down-supply and
                                                                 ; :builder-supply look for a writer
 :slicing     true                                               ; the dependence slice (§33)
 :effect-only :name}                                             ; :skip leaves effect-only couplings out
```

Drop a key to measure what that rule costs or buys on your tree — e.g. `:rules` without
`:stale-producers` stops a stale caller (a writer or resolver whose *callee* changed) from
re-deriving its supply, and `:fixes` without `:f6` makes the keywords of pull patterns and
queries count as production again.

The opt-in rules widen the named set and are off until calibrated on your tree (design §31.2):

- `:reader-callers` — the callers of a reader named through a keyword are stale too (a reader
  that hands the value to a caller which persists it no longer ends the cascade).
- `:wire-writes` — keywords a client sends in a Fulcro `transact!` are supply for the server
  code that reads them.
- `:reader-pass-down` — a reader named through a keyword that hands the value to a writer
  supplies that writer's keywords (by default only changed vars and their stale callers do).
- `:declared-body-reads` — a resolver or mutation also reads what its *body* reads, not only
  its declared input. Turn it on when your resolvers are hand-written and derive one attribute
  from another they pull.

`clojure -M:demo` in this repository shows each of these on a small app, off and on
(`demo/README.md`).

While either is off, the recall frontier says so.

## Reading the output

- `:changes` — each changed var once: `:write-coupled?` (is it on the supply side of the data
  edge?) and `:supply` — the keywords whose production this change made `:appeared`,
  `:disappeared`, or left `:retained`.
- `:keywords` — each perturbed keyword once: `:producers` (who perturbed it), `:hop`, `:delta`.
- `:candidates` — one per affected file; `:change` is the changed var(s) that file is reachable
  from; each `:affects` entry has `:via-keywords`, `:stale-via` (call coupling), `:hop`, `:rank`
  and `:dependence`.
- `:dependence` (on affects and keywords) — `:value`: a changed value can arrive there, as far
  as each var's own source shows. `:effect`: the changed code runs on that path but nothing it
  computes arrives — e.g. the readers of a resolver's outputs when the only thing that changed
  is a helper the resolver calls for logging. Effect-only couplings are **not removed**: they
  are ranked last and counted in `:run :named-by-dependence` and on the frontier. Set
  `:effect-only :skip` to leave them out. When the slicer cannot locate the change inside a
  var, that var is not sliced and everything through it is `:value`.
- A changed var's name may be a **pseudo-var** for a top-level form that defines no var:
  `ns/defmethod<multi><dispatch>`, `ns/extend-type<T>`, `ns/reg!<evt.paid>`, `ns/ns`.
- `:supply :passed-down {K #{writer}}` on a change — keywords the changed var does not
  construct itself but supplies by handing a value to that writer.
- `:run :recall-frontier` — what this run could not see. Besides the standing classes it lists
  the dynamic-keyword sites inside this change's radius, the registered sink namespaces, and
  any changed var that constructs keywords but was treated as a pure reader.

## Reviewing a radius — `blast-radius review`

```bash
blast-radius review blast-radius.edn                              # start: everything at hop 1
blast-radius review blast-radius.edn --verdicts verdicts.edn --batch 20
```

`verdicts.edn` is an EDN map of the judgements made so far:

```clojure
{myapp.report/aging-report :affected    ; the change does (or may) alter what it does/produces
 myapp.export/status-of    :clear}      ; behavior AND output unaffected — only this prunes
```

The plan (EDN on stdout) has `:next` — candidates whose parent is settled, lowest hop first,
each with `:because`; `:pending` — waiting on an unjudged parent; and `:pruned` — candidates
every derivation of which runs through a `:clear` var, with `:cut-by`. Nothing is deleted from
`blast-radius.edn`. When unsure, answer `:affected`: a var that changes behavior acceptably
still hands different data to its readers.

## Measuring recall on your history — `blast-radius evaluate`

```bash
blast-radius evaluate HEAD --commits 50 --out-file eval.edn
blast-radius evaluate HEAD --commits 50 --extra-rules reader-callers    # compare
```

For each of the last N non-merge commits that changed vars in at least two analyzed files, it
generates the radius of **one** file's changes and checks whether the **other** changed files
are named. The summary reports:

- `:directed` — recall over every (seed file, co-changed file);
- `:pairs` — recall over unordered pairs, named from either side (the fairer number: a writer
  names its readers, never the reverse);
- `:named-files`, `:radius-fraction` — what each single-file radius costs.

Co-change is a proxy — files also change together for reasons no analysis can see — so read
the numbers **relative to another run**, not as absolute recall. With `--out-file`, each
trial's `:missed` files are listed: the place to look for a real recall hole (an unregistered
sink, a wrapper macro, a dynamic keyword). `--max-files n` (default 30) skips sweeping commits.
One clj-kondo analysis per commit is needed the first time; later runs reuse the cache.

## Performance

The static analysis is done at the **tree of the NEW ref** (faithful per-commit) and cached by
**tree-SHA** under `<repo>/.blast-radius`, so the expensive clj-kondo pass runs once per source
tree.

- **Cold** (new tree): ~80s on dataico (≈3,800 files) — dominated by native clj-kondo.
- **Warm** (analysis cache hit, same tree): ~16s.

The old ref is linted too, but only for the **changed files** (to see productions that
disappeared), and that result is cached by tree-SHA + file set.

(A future derived-artifact cache — graph/index/dictionary/profiles by tree-SHA — would take warm
runs to ~2s and make a pure-bb warm-query front-end attractive.)
