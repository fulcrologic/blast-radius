(ns blast-radius.review
  "Verdict-gated review planning over a finished `blast-radius.edn` (design §11.1 — adjudicate
   hop n before spending on hop n+1).

   The candidate generator names EVERYTHING reachable (§7); it cannot know which reached vars
   really changed behavior. The precision pass can, one candidate at a time — and each answer
   decides whether the candidates DERIVED from that one still need looking at. A reader that
   is judged unaffected re-derives nothing, so what was named only through it is moot.

   `plan` is that bookkeeping, as pure data: given the result and the verdicts so far it
   returns the next candidates worth adjudicating, the ones waiting on an open verdict, and
   the ones no live derivation reaches any more. It never edits the named set — a pruned
   candidate stays in `blast-radius.edn`; the plan only says the review can skip it, and why.

   VERDICTS are `{var-sym verdict}`:

     * `:affected` — the change does (or may) alter what this var does/produces. Its own
                     derived candidates stay live. Use this when unsure (recall-first).
     * `:clear`    — the var's behavior AND output are unaffected by the change. Only this
                     verdict prunes. A var that is affected but judged *acceptable* is still
                     `:affected` — its readers see different data."
  (:require
   [clojure.edn :as edn]))

(defn derivation
  "Returns `{:seeds #{sym} :targets {sym affect} :parents {sym #{sym}}}` — the derivation
   graph recorded in `result` (a parsed `blast-radius.edn`). A target's parents are the vars
   it was named THROUGH: the callee(s) it is stale via, and the producer(s) of each keyword
   that connects it. Each `affect` is the output's affect map plus its `:file`."
  [result]
  (let [producers (fn [k] (get-in result [:keywords k :producers]))
        targets   (into {}
                        (for [c (:candidates result), a (:affects c)]
                          [(:target-sym a) (assoc a :file (or (:file a) (:file c)))]))]
    {:seeds   (into #{} (map :sym) (:changes result))
     :targets targets
     :parents (into {}
                    (map (fn [[t a]]
                           [t (disj (into (set (:stale-via a)) (mapcat producers) (:via-keywords a)) t)]))
                    targets)}))

(defn- live-targets
  "Returns the set of targets that still have a live derivation: a parent that is a root (a
   changed var, or a var the output does not describe — never assumed clear), or a live
   parent not judged `:clear`. A target with no recorded parent is live (recall-first)."
  [{:keys [seeds targets parents]} verdicts]
  (let [root?    (fn [p] (or (contains? seeds p) (not (contains? targets p))))
        carries? (fn [live p] (or (root? p) (and (contains? live p) (not= :clear (get verdicts p)))))]
    (loop [live #{}]
      (let [live' (into live
                        (filter (fn [t]
                                  (let [ps (get parents t)]
                                    (or (empty? ps) (some #(carries? live %) ps)))))
                        (keys targets))]
        (if (= live live') live (recur live'))))))

(defn plan
  "Returns the review plan for `result` (a parsed `blast-radius.edn`) given `verdicts`
   (`{var-sym :affected|:clear}`, default none):

     `{:counts {:named :affected :clear :next :pending :pruned}
       :next    [{:target-sym :file :hop :rank :via-keywords :stale-via :because #{parent}} …]
       :pending [sym …]
       :pruned  [{:target-sym :file :hop :cut-by #{parent}} …]
       :unknown-verdicts #{sym}
       :done?   bool}`

     * `:next`    — unjudged candidates with a SETTLED live parent (a changed var, or a var
                    already judged `:affected`), lowest hop first, then highest rank. These
                    can be adjudicated now; `:because` names the settled parent(s). With
                    `(:batch opts)` only that many are returned (`:counts :next` is the total).
     * `:pending` — unjudged and still live, but every live parent is itself unjudged: the
                    answer may make them moot, so they wait.
     * `:pruned`  — unjudged candidates no live derivation reaches: every path to a change
                    runs through a var judged `:clear`. `:cut-by` are the cleared / pruned
                    parents. Skippable, not deleted.
     * `:done?`   — nothing left in `:next` or `:pending`.

   With no verdicts, `:next` is exactly hop 1 and nothing is pruned."
  ([result] (plan result {} {}))
  ([result verdicts] (plan result verdicts {}))
  ([result verdicts {:keys [batch]}]
   (let [{:keys [seeds targets parents] :as graph} (derivation result)
         verdicts (or verdicts {})
         live     (live-targets graph verdicts)
         settled? (fn [p] (or (contains? seeds p)
                              (not (contains? targets p))
                              (and (contains? live p) (= :affected (get verdicts p)))))
         open     (remove #(contains? verdicts %) (keys targets))
         by-order (fn [syms] (sort-by (fn [t] [(or (:hop (targets t)) 0) (- (or (:rank (targets t)) 0)) (str t)]) syms))
         ready    (by-order (filter (fn [t] (and (contains? live t)
                                                 (let [ps (get parents t)]
                                                   (or (empty? ps) (some settled? ps)))))
                                    open))
         ready?   (set ready)
         pending  (by-order (filter #(and (contains? live %) (not (ready? %))) open))
         pruned   (by-order (remove #(contains? live %) open))
         count-of (fn [v] (count (filter (fn [[s x]] (and (= v x) (contains? targets s))) verdicts)))]
     {:counts  {:named    (count targets)
                :affected (count-of :affected)
                :clear    (count-of :clear)
                :next     (count ready)
                :pending  (count pending)
                :pruned   (count pruned)}
      :next    (mapv (fn [t]
                       (-> (select-keys (targets t) [:target-sym :file :hop :rank :via-keywords :stale-via])
                           (assoc :because (into #{} (filter settled?) (get parents t)))))
                     (cond->> ready batch (take batch)))
      :pending (vec pending)
      :pruned  (mapv (fn [t]
                       (-> (select-keys (targets t) [:target-sym :file :hop])
                           (assoc :cut-by (into #{}
                                                (filter #(or (= :clear (get verdicts %))
                                                             (not (contains? live %))))
                                                (get parents t)))))
                     pruned)
      :unknown-verdicts (into #{} (remove #(contains? targets %)) (keys verdicts))
      :done?   (and (empty? ready) (empty? pending))})))

(defn plan-files
  "Reads `result-file` (a `blast-radius.edn`) and optional `verdicts-file` (an EDN map
   `{var-sym :affected|:clear}`), and returns `(plan result verdicts opts)`."
  [result-file verdicts-file opts]
  (plan (edn/read-string (slurp result-file))
        (when verdicts-file (edn/read-string (slurp verdicts-file)))
        opts))
