# The demo app

`tally` is a made-up invoicing app: about twenty small namespaces, written so that each kind
of coupling Blast Radius follows — and each kind it cannot — occurs the way it does in
ordinary code. `scenarios.edn` holds one edit per scenario and what the radius must then say.

It is here to try the tool on something that reads like a source base, and to keep it honest:
`clojure -M:test` runs every scenario and fails when one stops holding.

```bash
clojure -M:demo                      # every scenario, one line each
clojure -M:demo --list               # names and what each one edits
clojure -M:demo tx-data-builder      # one scenario in full: the edit, the radius, the checks
clojure -M:demo --sandbox /tmp/tally # leave the git repository behind (a branch per scenario)
```

Needs `git` and `clj-kondo` on the PATH, like the tests. Run from the repository root.

Blast Radius compares two git refs, so the runner copies the app into a throwaway git
repository tagged `base`, commits each scenario's edit on its own branch and runs the real
pipeline over `base..<scenario>`.

## Reading a scenario

```
== tx-data-builder ===========================================================
The pure function that builds an invoice's totals changes its tax rate. It
writes nothing and calls nothing that writes: its caller `recalculate!` hands
the map to `store-totals!`.

 edit src/main/tally/invoice.clj
   - (money/tax-for net 0.20M)
   + (money/tax-for net 0.21M)

 changed invoice/compute-totals (modified, on the supply side)
          retained #{:invoice/subtotal :invoice/tax :invoice/total}
 named   6 coupling(s) in 4 file(s): 6 by value, 0 by effect only
   hop 1  value   invoice/open-invoices            via :invoice/total
   hop 1  value   invoice/recalculate!             calls invoice/compute-totals
   hop 1  value   payment/balance                  via :invoice/total
   hop 1  value   ui.invoice/InvoiceTotals         via :invoice/total
   …
   ok   tally.payment/balance is named via #{:invoice/total} by value
   ok   :invoice/subtotal is perturbed {:dependence :effect}
   ok   tally.resolvers/invoice-totals is not named

 KNOWN GAP: `resolvers/invoice-totals` reads the stored total in its body and
            derives `:invoice/balance` and `:invoice/display-total` from it. …
```

- **changed** — the changed vars, and what the change did to the keywords each supplies.
- **named** — every coupling, by derivation depth. `via` is the keyword that connects it,
  `calls` the changed or stale function it calls. `value` means a changed value can arrive
  there as far as the source shows; `effect` means the changed code only runs on the path.
- **ok / FAIL** — the scenario's own expectations (`:expect` in `scenarios.edn`). They pick
  out the couplings the scenario is about; the list above them is the whole radius.
- **KNOWN GAP** — a coupling that exists in the app and is *not* named with these options. The
  scenario asserts that too, so closing the gap shows up as a failing check to update.

## The app

| file | what couples it to the rest |
|---|---|
| `db.clj` | a facade over the database library, registered in `.blast-radius.edn` (`:sink-ns-aliases`) |
| `invoice.clj` | `compute-totals` builds tx data that `recalculate!` hands to `store-totals!`; `set-due-in!` computes a value another function writes; a pull pattern in a `def`; a Datalog query |
| `money.clj` | pure helpers under everything |
| `pricing.clj`, `pricing/tiers.clj` | a multimethod, and its methods in another namespace |
| `payment.clj` | writes through `audit/record!`, a wrapper that is **not** registered; `::receipt-no` and `::model/source` keywords; emits an event |
| `audit.clj` | the unregistered write wrapper: stores the tx it is given plus an audit entry |
| `events.clj`, `events/handlers.clj` | handlers registered at load time (top-level forms that define no var) and the function that dispatches to them (`:dispatch-edges`) |
| `notify.clj` | a protocol, a `defrecord` implementing it, and `extend-type nil` |
| `rates.clj` | an atom: one function resets it, another derefs it |
| `tenant.clj` | a dynamic var: one function binds it, another reads it |
| `specs.clj` | `s/def`s — attached to keywords, referred to by nothing |
| `resolvers.clj` | Pathom resolvers that derive outputs from stored attributes, and a mutation |
| `attributes.cljc` | a RAD `defattr` |
| `ui/*.cljs` | Fulcro components that query attributes and destructure them from props; a `transact!` that sends params to the server mutation |
| `report.clj` | read-only code |
| `log.clj` | a logging helper everything calls and nothing uses the result of |
| `export.clj` | reads attributes through `(keyword "invoice" field-name)` |
| `legacy.clj` | functions defined inside a `when-not` |
| `system.clj` | startup: resets one atom, calls the function that resets another |

## The scenarios

**Values on their way to a writer**

| scenario | the edit | what it shows |
|---|---|---|
| `tx-data-builder` | the tax rate in `compute-totals` | a pure builder is on the supply side because its *caller* hands the map to a writer (rule `:builder-supply`); the total and the tax carry the change, the subtotal beside them does not |
| `tx-data-builder-body-reads` | same, with `:declared-body-reads` | the resolver that derives the balance from the stored total is a reader of the total |
| `helper-of-a-builder` | the rounding mode in `round2` | a helper two calls below the builder: `compute-totals` is only stale, and still supplies `:invoice/total` (`:built-for`) |
| `value-passed-down` | the date `set-due-in!` computes | the changed function constructs no keyword; the writer it calls does (rule `:pass-down-supply`) |
| `handler-to-builder-to-writer` | the currency the mutation passes on | the keyword is named by the function *between* the changed one and the writer |
| `auto-resolved-keywords` | the receipt number format | `::receipt-no` resolves to the same keyword on both sides, through an unregistered wrapper |
| `writer-stops-writing` | a handler stops writing `:invoice/paid-at` | a production that disappears reaches its readers too |

**Value or only effect**

| scenario | the edit | what it shows |
|---|---|---|
| `logging-helper` | what `log/info!` prints | 2 by value (the direct callers), the rest by effect only, ranked last; the protocol's callers are not named — one implementation's logging does not cross the dispatch boundary |
| `logging-helper-without-boundaries` | same, with `:boundaries #{}` | the protocol's callers and the event emitter come back |
| `logging-helper-skip-effects` | same, with `:effect-only :skip` | the 2, and a frontier line counting what was left out |
| `helper-of-one-output` | the formatter behind one resolver output | the component reading `:invoice/display-total` by value; readers of the other three outputs by effect |
| `one-key-of-a-resolver` | one entry of a resolver's result map | the same split for an edit inside the resolver |
| `pure-reader` | a read-only report row | its caller, and nothing else: no data blast from code on no write path |

**Calls that are not written as calls**

| scenario | the edit | what it shows |
|---|---|---|
| `method-in-another-ns` | a `defmethod` body | the method is the changed unit; the multimethod "calls" it, and so on up to the stored total |
| `method-added` | a new `defmethod` | a new dispatch target for every caller of the multimethod |
| `record-method` | a protocol method in a `defrecord` | protocol fn → implementation, then through the event bus to the code that emits |
| `extend-type` | the `extend-type nil` implementation | a form that defines no var is still a unit of change |
| `registered-handler` | a handler registered with `events/on!` | registrar → dispatcher from `:dispatch-edges` |

**State**

| scenario | the edit | what it shows |
|---|---|---|
| `shared-atom` | what `rates/refresh!` stores | the reader of the atom, with no call path and no keyword between them; `db/conn` (another atom the stale caller resets) by effect only |
| `shared-atom-reader-callers` | same, with `:reader-callers` | the callers of that reader, and what they go on to store |
| `dynamic-var` | what `with-tenant` binds | the reader of the dynamic var; a key the binding no longer carries (`:disappeared`) |
| `dynamic-var-reader-callers` | same, with `:reader-callers` | the function that stamps the tenant on a tx, and its writer |

**Declarations and the wire**

| scenario | the edit | what it shows |
|---|---|---|
| `spec` | an `s/def` | the users of the keyword the spec is registered under |
| `rad-attribute` | the enumerated values of a `defattr` | readers of the attribute by value; a value that appeared |
| `pull-pattern` | an attribute added to a pull pattern | a pattern asks, it does not supply: what is named comes through its stale callers |
| `client-params` | what the client sends with a mutation | **nothing named** — client params are not supply by default; the frontier says so |
| `client-params-wire-writes` | same, with `:wire-writes` | the server mutation that receives them and the reader of what it stores |

**What stays unnamed, and says so**

| scenario | the edit | what it shows |
|---|---|---|
| `dynamic-keyword` | the writer of `:invoice/number` | readers by keyword, including the functions `legacy.clj` defines inside a `when-not`; **not** the export that builds the keyword at run time — the frontier counts such sites |
| `ns-form` | a `:require` is added | nothing named; the frontier says which ns form changed (loading a namespace can register handlers) |
| `comment-only` | a comment | no changed var |

## What the radii here are like

They are over-approximations, on purpose, and a few habits of the tool are easy to see on an
app this small:

- **Identity keys from a changed writer.** A changed function that writes
  `{:invoice/id id …}` supplies `:invoice/id`, and nearly everything reads it. (A *stale*
  caller does not re-supply identity keys; a changed one does.)
- **Enum values are keywords too.** `:status/paid` written by a handler and listed in a spec's
  set couple the two; so do `:source/manual` and `model/sources`.
- **An unknown call mixes.** A map handed to a project function that is not a registered sink
  counts as flowing into all of that call's keys. `:sink-ns-aliases` (or a sinks file) is what
  makes the split by key exact.
- **Dispatch cannot be sliced.** `emit!` calls whatever was registered; whether a changed
  handler's value comes back out of it is unknown, so it counts as flowing.

## Trying your own edit

```bash
clojure -M:demo --sandbox /tmp/tally                     # the app as a git repository, tagged `base`
git -C /tmp/tally checkout -q -b mine base
$EDITOR /tmp/tally/src/main/tally/invoice.clj
git -C /tmp/tally commit -qam "my edit"
clojure -M -m blast-radius.cli base..mine --repo-root /tmp/tally --out-file /tmp/tally/mine.edn
```

or, without leaving this repository, add a scenario to `scenarios.edn`:

```clojure
{:name   "my-edit"
 :about  "What is edited and why it is interesting."
 :edits  [["src/main/tally/invoice.clj" "old text" "new text"]]
 :opts   {:extra-rules #{:reader-callers}}          ; optional
 :expect {:named {tally.payment/balance {:via #{:invoice/total} :dependence :value}}
          :not-named [tally.report/aging-row]}}
```

and run `clojure -M:demo my-edit`. `:expect` understands `:changed`, `:named` (with `:via`,
`:stale-via`, `:dependence`, `:hop`), `:not-named`, `:keywords`, `:passed-down`, `:frontier`
and `:count` (see `blast-radius.demo/check`).
