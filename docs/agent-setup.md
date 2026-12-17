# Setting up Blast Radius in a project — instructions for an AI agent

**If you are a person:** open a session with your coding agent in the root of the project you
want to analyze and tell it: *"Read this file and follow it to set up Blast Radius for this
project."* Give it this file (or its URL). The rest is written to the agent.

**If you are the agent:** your job is to write a correct `.blast-radius.edn` at the root of
this repository, prove that it works, and report what you configured and why. Follow the steps
in order. Everything you put in the file must come from something you saw in this codebase.

---

## 1. What you are configuring, and what a mistake costs

Blast Radius takes two git refs and names every piece of code the change could affect. It
follows two kinds of edge:

- **calls** — the callers of a changed function, transitively;
- **data** — a function that *writes* a namespaced keyword (`:invoice/total`) is coupled to
  every function that *reads* it, with no call path between them.

Almost all of that is found from the source with no help. The config file exists for what
cannot be seen from the source alone: which namespaces are *this project's*, where its I/O
boundary is, and which of its own macros and wrappers stand in for things the tool knows by
their stock names.

Two rules follow from how the tool is used:

1. **A missing entry is a silent hole.** If the project writes to its database through
   `myapp.db/save!` and the tool does not know that function writes, then every function that
   persists data looks like a pure computation, and its readers are never named. Nothing
   errors. Step 4 is where this is decided; spend your effort there.
2. **An entry you guessed is worse than none.** Do not add a key because it appears in an
   example here. Add it because you found the wrapper, macro or registry it describes, and say
   where in a comment.

Do **not** on your own initiative:

- add a `:trust-list` — it is the only setting that *removes* results, and only the project's
  owner may declare something unbreakable;
- set `:fixes` or `:rules` — they exist for ablation experiments;
- turn on `:extra-rules` or `:effect-only :skip` without the measurement in step 8;
- set `:base-clj-path` — it reads one specific project's dispatch table.

## 2. Prerequisites

Check, and stop to tell the user if one is missing rather than working around it:

```bash
git --version && java -version && bb --version && clj-kondo --version && command -v blast-radius
```

`blast-radius` is installed with
`bbin install https://raw.githubusercontent.com/fulcrologic/blast-radius/main/bin/blast-radius.bb --as blast-radius`.
Installing tools on the user's machine is their decision: ask first.

The working tree may be dirty; the tool reads commits, not the working tree. It does read
`.blast-radius.edn`, the sinks file and the `.clj-kondo/` directory from the working tree.

## 3. The two required keys

```clojure
{:ns-prefixes ["myapp."]      ; namespace PREFIXES that are this project's code (keep the dot)
 :paths       ["src/main"]}   ; repo-relative source directories to analyze
```

- **`:paths`** — read `deps.edn` (`:paths` and the aliases' `:extra-paths`), `project.clj`
  (`:source-paths`), `shadow-cljs.edn`, `bb.edn`. Include every directory of production
  source: `.clj`, `.cljs` and `.cljc` all count, and client code matters (it reads what the
  server produces). Leave out test, dev and generated directories unless the user wants test
  namespaces named as affected code — say which you chose. The default is `["src/main"]`;
  a project whose source is in `src/` gets **nothing** analyzed until you set this.
- **`:ns-prefixes`** — every namespace under `:paths` must start with one of these. The
  default belongs to another project, so this key is never optional. Calls into namespaces
  outside the prefixes are not followed.

### Survey the project

Save this as a script outside the repository (a temp directory) and run it from the repository
root. It prints the facts the next steps need.

```clojure
#!/usr/bin/env bb
;; usage: bb survey.clj <ns-prefix> <path> [<path> …]      e.g.  bb survey.clj myapp. src/main
(require '[clojure.edn :as edn] '[clojure.java.shell :as sh] '[clojure.string :as str])

(let [[prefix & paths] *command-line-args*
      _    (when (or (nil? prefix) (empty? paths))
             (println "usage: bb survey.clj <ns-prefix> <path> [<path> …]") (System/exit 2))
      cfg  "{:output {:analysis {:keywords true} :format :edn}}"
      out  (:out (apply sh/sh "clj-kondo" "--lint" (concat paths ["--config" cfg])))
      {:keys [var-definitions var-usages namespace-definitions]} (:analysis (edn/read-string out))
      mine?   #(str/starts-with? (str %) prefix)
      top     (fn [n freqs] (take n (sort-by (comp - val) freqs)))
      section (fn [title] (println) (println (str "== " title)))
      core?   #(contains? #{"clojure.core" "cljs.core"} (namespace %))]
  (section "A. namespaces by leading segment")
  (doseq [[seg n] (top 10 (frequencies (map #(first (str/split (str (:name %)) #"\.")) namespace-definitions)))]
    (println (format "  %5d  %s." n seg)))

  (section "B. macros that define vars")
  (doseq [[m n] (top 40 (frequencies (keep :defined-by var-definitions))) :when (not (core? m))]
    (println (format "  %5d  %s" n m)))

  (section "C. external namespaces called from project code")
  (doseq [[to n] (top 40 (frequencies (keep #(when (and (mine? (:from %)) (not (mine? (:to %)))
                                                        (not (core? (symbol (str (:to %)) "x"))))
                                              (:to %))
                                           var-usages)))]
    (println (format "  %5d  %s" n to)))

  (section "D. calls made at the top level of a file")
  (doseq [[f n] (top 30 (frequencies (keep #(when (and (nil? (:from-var %)) (mine? (:from %)))
                                              (symbol (str (:to %)) (str (:name %))))
                                           var-usages)))
          :when (and (not (core? f)) (> n 1))]
    (println (format "  %5d  %s" n f)))

  (section "E. most-called project functions")
  (doseq [[f n] (top 30 (frequencies (keep #(when (and (mine? (:to %)) (not= (:from %) (:to %)))
                                              (symbol (str (:to %)) (str (:name %))))
                                           var-usages)))]
    (println (format "  %5d  %s" n f))))
```

Run it once per prefix if there are several. **A** confirms `:ns-prefixes`. **B–E** are used
below. On a large tree the lint takes a minute or more.

### Make sure clj-kondo understands the project's macros

The tool sees the code the way clj-kondo does, using the project's own `.clj-kondo/`
configuration. A function defined by a macro clj-kondo does not understand **does not exist**
for the tool: its body is attributed to nothing.

- A macro that appears in **D** (called at top level, many times) but not in **B** (defines
  vars) and whose calls look like `(defthing name …)` is one clj-kondo does not understand.
  Fix it in `.clj-kondo/config.edn` — usually
  `{:lint-as {myapp.macros/defhandler clojure.core/defn}}` (or `clojure.core/def`). This is an
  ordinary clj-kondo setting the project benefits from anyway; tell the user you added it.
- If the project has no `.clj-kondo/` directory and uses libraries that ship clj-kondo
  configs (Fulcro, Guardrails, Pathom…), the standard import is
  `clj-kondo --copy-configs --dependencies --lint "$(clojure -Spath)"`. It adds files to the
  repository: propose it, do not do it silently.

Re-run the survey after changing clj-kondo configuration.

## 4. The I/O boundary — the step that matters most

The tool decides who **supplies** a keyword by finding the calls that write: a function is on
the supply side when a value it builds can reach a *write sink*. It finds what a read
**returns** by the *read sinks*. The bundled registry knows these library functions:

| library | write | read (`:source?`) |
|---|---|---|
| `datomic.api` | `transact` `transact-async` | `q` `pull` `datoms` `index-range` `entity` |
| `datomic.client.api` | `transact` `with` | `q` `pull` `pull-many` `index-pull` `index-range` `datoms` |
| `next.jdbc` | `execute!` `execute-one!` | `execute!` `execute-one!` `plan` |
| `org.httpkit.client` | `post` `request` | `get` `request` (not `:source?`) |
| `clj-http.client` | `post` | `get` (not `:source?`) |
| `amazonica.aws.sqs` | `send-message` | `receive-message` (not `:source?`) |
| `com.fulcrologic.fulcro.components` | `transact!` `transact!!` (client → server; only with rule `:wire-writes`) | |

Work out, from survey section **C** and by reading code, how this project does I/O:

1. **Which libraries persist or send data?** Databases, HTTP clients, queues, caches, object
   stores, mail. Anything not in the table above is unknown to the tool.
2. **Is each one called directly all over the code, or through a project wrapper?** Section
   **E** lists the most-called project functions; an I/O facade is usually near the top. Open
   the candidate namespaces and read them. Follow wrappers of wrappers: what matters is the
   function the *rest of the code* calls.

Then choose, per boundary:

**(a) Called directly, library in the table** — nothing to configure.

**(b) A project namespace re-exports a library under the same function names and argument
order** (`myapp.db/transact`, `myapp.db/q`, `myapp.db/pull` over Datomic):

```clojure
:sink-ns-aliases {myapp.db datomic.api}     ; wrapper namespace -> the library namespace
```

**(c) Anything else** — a wrapper with its own names (`save-entity!`, `run-query`), a library
not in the table, a wrapper that adds arguments. Write a sinks file and point the config at
it:

```clojure
:sinks-file ".blast-radius-sinks.edn"       ; repo-relative; commit it
```

**A project sinks file replaces the bundled registry — it is not merged.** Start it with
every entry from the table that the project uses, then add the project's own. Keys are fully
qualified symbols:

```clojure
{;; bundled entries this project uses
 datomic.api/transact {:io #{:write}}
 datomic.api/q        {:io #{:read} :source? true}
 datomic.api/pull     {:io #{:read} :source? true :pattern-arg 1}
 ;; project wrappers — src/main/myapp/db.clj
 myapp.db/save!       {:io #{:write}}
 myapp.db/find-by     {:io #{:read} :source? true}
 myapp.db/pull-entity {:io #{:read} :source? true :pattern-arg 2}
 ;; a library the bundled registry does not know
 taoensso.carmine/set {:io #{:write}}
 taoensso.carmine/get {:io #{:read}}}
```

- `:io` — `#{:read}`, `#{:write}` or both. Required.
- `:source? true` — only for a **read** whose result is data keyed by this project's own
  namespaced keywords (a database returning `:invoice/total`). Not for HTTP responses, queue
  messages or anything stringly-typed, and never on a pure write.
- `:pattern-arg n` — the 0-based position of a pull pattern / query argument. Keywords in a
  literal pattern there are then *reads*; without it a pull pattern's join keys look like
  data being produced.
- `:wire? true` — a client-to-server send. Only for the equivalents of Fulcro's `transact!`.

Register a wrapper even when it only forwards to a library call the tool already knows. A
write is found either way, but the *callers* of an unregistered wrapper are not known to be
writers, and the tool cannot tell which keys of a map handed to it are affected by a change.

When several layers wrap each other, register the outermost function ordinary code calls, and
keep the inner ones too.

## 5. Declarations

Survey section **B** lists the macros that define vars. For each one that is not from
`clojure.core`, decide what it is by reading two or three of its uses.

Built in, nothing to configure: Pathom 2 and 3 `defresolver` / `defmutation`, Fulcro
`defmutation` and `defsc`, RAD `defattr`.

| the macro… | key | value |
|---|---|---|
| wraps a Pathom resolver, mutation, or RAD attribute and keeps the stock shape (`::pco/input` / `::pco/output` config map; `(defattr sym :k/w :type {…})`) | `:declaration-macros` | `{myapp.pathom/defresolver :resolver, myapp.pathom/defmutation :mutation, myapp.model/defattr :attribute}` — fully qualified symbols |
| defines a UI component with `:query` / `:ident` like `defsc` | `:component-macros` | `["defscreen"]` — names; replaces the default, so include `"defsc"` if both are used |
| is shaped like `defn` — `(head name [params] body…)`, last body form is the value | `:function-macros` | `["defhandler"]` — names. Built in: `defn` `defn-` `fn` `defmacro` `defmethod` `defresolver` `>defn` `>defn-` |
| is called as `(head :some/keyword …)` and *defines* something about that keyword (a spec, a schema entry) | `:definition-forms` | `#{myapp.schema/defkey}` — fully qualified. Built in: `clojure.spec.alpha/def`, `cljs.spec.alpha/def`. Look in section **D** too |

A macro that changes the shape (its own option names instead of `::pco/output`) cannot be
described by `:declaration-macros`. Leave it out and list it in your report as a limitation.

**Fulcro RAD only:** if a model namespace collects attributes into a registry
`(def auto-resolved-attributes …)` from which RAD generates resolvers, add

```clojure
:rad-resolvers {:model-file "src/main/myapp/model.cljc" :registry-def auto-resolved-attributes}
```

## 6. Coupling that is not a call or a keyword

**Registries (`:dispatch-edges`).** Multimethods and protocols are followed automatically.
A project's own registry is not: code registers a handler under a key, and some other function
looks it up and calls it. Look in survey section **D** for a project or library function called
repeatedly at the top level with a keyword and a function — `(reg-event-fx :cart/add (fn …))`,
`(on! :invoice/paid handler)`, `(register-job! …)`. For each, find the function that runs what
was registered and map registrar → dispatcher, both fully qualified:

```clojure
:dispatch-edges {myapp.events/on!     myapp.events/emit!
                 myapp.jobs/register! myapp.jobs/run-job!}
```

**Both functions must belong to this project** (inside `:ns-prefixes`); an entry naming a
library function does nothing. A library registry needs no entry when its keys are namespaced
keywords: with re-frame, `(dispatch [:cart/add …])` and `(reg-event-fx :cart/add …)` are
already coupled through `:cart/add`. Un-namespaced ids (`:add-item`) are not followed at all —
if the project uses them, say so in your report.

If you cannot find the dispatcher, leave the registrar out and report it.

**Shared state (`:state-mutators`).** An atom, ref, volatile or dynamic var held in a `def` is
followed automatically when it is changed with `swap!`, `reset!`, `vswap!`, `alter-var-root`,
`send`, `binding`, `with-redefs` and their relatives. If the project has its own function that
mutates the state passed as its **first argument** — `(update-cache! cache k v)` — add its name:

```clojure
:state-mutators ["update-cache!"]
```

**Tenant identity (`:ownership-keywords`).** In a multi-tenant app nearly every entity carries
the tenant's key, and nearly every query reads it; the tool ranks couplings through that key
low. The default is `#{:company/id}`. If this project has a different one (`:tenant/id`,
`:org/id`, `:account/id`) set it. If you cannot tell, ask the user; if there is none, omit it.

## 7. Calls made only for their effect

```clojure
:void-fns #{myapp.log/audit! myapp.metrics/count! com.brunobonacci.mulog/log}
```

Fully qualified functions or macros whose return value is never used: logging, metrics,
tracing. Built in: the core printing functions and the level macros of
`clojure.tools.logging` and `taoensso.timbre`. Section **E** usually shows the project's own
logging wrapper among its most-called functions.

This key cannot lose a result. It only lets the tool label code that merely *runs* changed
logging as coupled "by effect" instead of "by value". Add what you find; do not hunt.

## 8. Run it, and read what it tells you

Validate the file as EDN first, then run a real change. Write output outside the repository:

```bash
blast-radius HEAD --out-file /tmp/br.edn            # the last commit
blast-radius "$(git merge-base origin/main HEAD)..HEAD" --out-file /tmp/br.edn
```

Pick two or three recent commits whose effect you can predict by reading them — at least one
that changes a function which writes to the database. `git log --oneline -20 -- <paths>`.
The first run on a tree lints all of it (minutes on a large project); later runs are cached
under `.blast-radius/`.

Check each of these and fix the config when one fails:

| look at | it should be | if not |
|---|---|---|
| the run completes | prints `Affected files: N` and a recall frontier | an EDN error means the config; `could not read ref` means the range; a clj-kondo failure means `:paths` |
| a commit that changed real code | at least the callers of what changed are named | zero results for every commit: `:paths` or `:ns-prefixes` is wrong |
| frontier line `coverage assumes the sink registry is complete … registered: …` | lists the namespace of every sink in force: each library, and each wrapper you put in a sinks file (a wrapper given by `:sink-ns-aliases` shows as its library) | a namespace missing: the sinks file was not found, or a symbol in it is misspelled |
| `:changes` in the output, for a changed function you know persists data | `:write-coupled? true` and a `:supply` listing the keywords it writes | `false`: the write it performs is not a registered sink, or the alias names the wrong namespace. Return to step 4 |
| frontier line `pure-reader prune: … changed var(s) construct keywords but are not write-coupled` | names only functions that really are read-only | a listed function that does write, send or return data to a framework: an unregistered sink, or an entry point reached by a registry you have not described (step 6) |
| frontier line `unread source: N var(s)` | small | large N: many functions are defined inside other forms or by a macro clj-kondo misreads — revisit the clj-kondo step |
| frontier line `dynamic keywords: N …` | — | nothing to configure; report N. Keywords built at run time cannot be connected |

Then measure against history. This lints one tree per commit the first time, so start small
and tell the user if it will take long:

```bash
blast-radius evaluate HEAD --commits 20 --out-file /tmp/br-eval.edn
```

It reports how often, when two files changed in the same commit, the radius of one named the
other (`:pairs :recall`), and what fraction of the codebase a radius names
(`:radius-fraction`). The numbers mean little alone — files change together for reasons no
analysis sees — but `/tmp/br-eval.edn` lists each trial's `:missed` files. Open a few. A missed
file that is coupled to the seed through a database write, a wrapper macro or a registry is a
hole in your config: fix it and run again. A missed file that changed alongside for unrelated
reasons is not.

### The opt-in rules

Four rules widen what is named and are off by default. Do not enable one because it sounds
useful. Enable it when the code shows the pattern **and** the measurement agrees: run
`evaluate` with and without `--extra-rules <rule>` and compare recall gained against
`:radius-fraction`.

| rule | the pattern in the code |
|---|---|
| `:declared-body-reads` | hand-written resolvers that pull stored attributes in their body and compute other attributes from them |
| `:wire-writes` | a Fulcro client whose mutations send namespaced keywords the server stores |
| `:reader-callers` | functions that read state or a stored value and return it to a caller which then persists it |
| `:reader-pass-down` | as above, where the reader itself hands the value to a writer |

If one earns its place: `:extra-rules #{:declared-body-reads}`. If you did not measure, leave
them off and name the candidates in your report.

## 9. Write the file and report

The finished file has the two required keys, then only the keys you found evidence for, each
with a comment saying where:

```clojure
{:ns-prefixes ["myapp."]
 :paths       ["src/main" "src/shared"]

 ;; myapp.db re-exports datomic.api under the same names (src/main/myapp/db.clj)
 :sink-ns-aliases {myapp.db datomic.api}
 ;; S3 and the audited write wrapper (src/main/myapp/storage.clj, myapp/audit.clj)
 :sinks-file ".blast-radius-sinks.edn"

 ;; myapp.pathom/defresolver adds auth, keeps the pco config map (src/main/myapp/pathom.clj)
 :declaration-macros {myapp.pathom/defresolver :resolver}

 ;; handlers registered in myapp.jobs.*, run by myapp.jobs/run-job! (src/main/myapp/jobs.clj)
 :dispatch-edges {myapp.jobs/register! myapp.jobs/run-job!}

 :ownership-keywords #{:tenant/id}
 :void-fns #{myapp.log/event!}}
```

Also:

- add `.blast-radius/` (the analysis cache), `blast-radius.edn` (the default output file) and
  `.clj-kondo/.cache/` (written by the survey's lint) to `.gitignore` if they are not there;
- leave `.blast-radius.edn`, the sinks file and any `.clj-kondo/` change uncommitted for the
  user to review, unless they asked you to commit.

Then tell the user, briefly:

1. **What you configured**, one line per key, with the file that justifies it.
2. **What you checked**: the commits you ran, whether each named what you expected, and the
   `evaluate` numbers if you ran it.
3. **What the tool will not see in this project**: I/O you could not classify, macros that do
   not fit a known shape, registries without an identifiable dispatcher, the dynamic-keyword
   count.
4. **Decisions that are theirs**: whether tests belong in `:paths`, any opt-in rule you think
   is worth measuring, and whether anything should go on a trust-list.

## Reference: every key

| key | type | default | step |
|---|---|---|---|
| `:ns-prefixes` | vector of prefix strings | another project's — always set | 3 |
| `:paths` | vector of repo-relative dirs | `["src/main"]` | 3 |
| `:sink-ns-aliases` | `{wrapper-ns library-ns}` | — | 4 |
| `:sinks-file` | repo-relative path; **replaces** the bundled registry | bundled | 4 |
| `:declaration-macros` | `{fq-macro :resolver\|:mutation\|:attribute}` | stock Pathom / Fulcro / RAD | 5 |
| `:component-macros` | vector of macro names | `["defsc"]` | 5 |
| `:function-macros` | vector of macro names (added to built-ins) | `defn`-family | 5 |
| `:definition-forms` | set of fq symbols (added to built-ins) | `s/def` | 5 |
| `:rad-resolvers` | `{:model-file path :registry-def symbol}` | — | 5 |
| `:dispatch-edges` | `{fq-registrar fq-dispatcher}`, both project functions | — | 6 |
| `:state-mutators` | vector of fn names (added to built-ins) | `swap!` `reset!` … | 6 |
| `:ownership-keywords` | set of keywords | `#{:company/id}` | 6 |
| `:void-fns` | set of fq symbols (added to built-ins) | printing, tools.logging, timbre | 7 |
| `:extra-rules` | set of rule keywords | `#{}` | 8 — measure first |
| `:effect-only` | `:name` \| `:skip` | `:name` | leave |
| `:pass-down-depth` | integer | `2` | leave |
| `:slicing` | boolean | `true` | leave |
| `:boundaries` | subset of `#{:platform :reference :message :dispatch}` | all | leave — ablate only to measure |
| `:presentation-prefixes` | vector of namespace prefixes | `[]` | UI namespaces whose reached vars supply nothing; measure first, the boundaries usually cover it |
| `:plumbing-keywords` | set of keywords | `#{}` | a change supplying one is reported HIGH RISK (with its reader count) instead of naming every reader; see the frontier's `wide keywords` line for candidates |
| `:hub-threshold` | integer | off | same treatment for any keyword read from at least N files; measure before using |
| `:trust-list` | `{:keywords #{} :vars #{} :namespaces #{"prefix"}}` | `{}` | the user's decision only |
| `:fixes`, `:rules` | sets | all on | leave |
| `:base-clj-path` | path | — | leave unset |
