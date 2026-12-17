(ns blast-radius.slice
  "Intra-var dependence slicing (design §33): does a perturbation that enters a var actually
   flow into what the var produces?

   The reach engine names a coupling whenever a var that produces `K` is changed or stale. That
   is complete, and it is coarse: a resolver that logs through a changed `log!` re-derives all
   of its outputs, and a one-key edit of a three-key map perturbs all three. This namespace
   answers the finer question from the var's own source, syntactically:

     ORIGINS  — where the perturbation enters the form: changed sub-forms (a seed), references
                to a stale callee, reads of a perturbed keyword, or the var's parameters.
     FLOW     — from each origin UP through the expressions that contain it: into the value of
                a map key, through a `let` binding to the uses of the bound name, into the
                arguments of a call, into the test of a conditional, and finally into the
                var's return value — or into a statement whose value is discarded.

   The result says which keywords the perturbation reaches by VALUE (`:keys`), whether it
   reaches the return value (`:return`), and which calls it is handed to (`:calls`). Anything
   else the var produces is perturbed, at most, by EFFECT (the changed code ran).

   The slice is an ORDERING signal, never a filter (§7): the caller labels a coupling
   `:dependence :effect` and ranks it lower, it does not drop it. So the analysis leans the
   same way throughout — when it cannot tell, the answer is \"flows\":

     * an unknown call MIXES its arguments: every keyword under it depends on the taint, and
       its result is opaque;
     * only a short list of core collection builders (`assoc`, `merge`, `conj`, …) are known to
       keep their other entries independent;
     * names are matched without scope (a shadowed local still carries taint);
     * a var whose shape is not understood (`:found? false`, an unknown defining macro) is
       reported as flowing everywhere."
  (:require
   [clojure.string :as str]
   [rewrite-clj.zip :as z]))

;;; ----------------------------------------------------------------------------
;;; Indexing: the form as a flat vector of nodes with parent links
;;; ----------------------------------------------------------------------------

(defn- add-node
  "Appends the form at `zloc` (and its children) to `nodes`. Returns `[nodes id]`, or nil when
   the location holds nothing. Metadata, namespaced-map prefixes and reader tags are looked
   THROUGH: the node recorded is the form they decorate."
  [nodes zloc parent idx]
  (when zloc
    (let [tag       (z/tag zloc)
          container (fn [kind from extra]
                      (let [id    (count nodes)
                            nodes (conj nodes (merge {:id id :kind kind :parent parent :idx idx} extra))]
                        (loop [c (z/down from), i 0, nodes nodes, kids []]
                          (cond
                            (nil? c) [(assoc-in nodes [id :kids] kids) id]
                            (= :uneval (z/tag c)) (recur (z/right c) i nodes kids)
                            :else (if-let [[nodes kid] (add-node nodes c id i)]
                                    (recur (z/right c) (inc i) nodes (conj kids kid))
                                    (recur (z/right c) i nodes kids))))))
          inner     #(some-> zloc z/down z/rightmost)]
      (case tag
        (:meta :meta* :namespaced-map) (add-node nodes (inner) parent idx)
        :reader-macro (let [form (inner)]
                        (if (and form (= :list (z/tag form)))
                          (container :vector form nil)      ; #?(:clj a :cljs b): alternatives
                          (add-node nodes form parent idx)))
        :list   (container :list zloc nil)
        :fn     (container :list zloc {:lambda? true})
        :vector (container :vector zloc nil)
        :set    (container :set zloc nil)
        :map    (container :map zloc nil)
        (:quote :syntax-quote :unquote :unquote-splicing :deref :var :eval)
        (container :wrap zloc nil)
        (:whitespace :newline :comma :comment :uneval) nil
        (let [v    (try (z/sexpr zloc) (catch Exception _ ::unreadable))
              v    (if (= ::unreadable v) (z/string zloc) v)
              kind (cond (keyword? v) :kw (symbol? v) :sym :else :lit)]
          [(conj nodes {:id (count nodes) :kind kind :parent parent :idx idx :val v}) (count nodes)])))))

(defn index-form
  "Parses the source text of ONE top-level form and returns its node index
   `{:nodes [{:id :kind :parent :idx :kids :val}] :refs {name [id]}}`, or nil when the text
   cannot be read. `:kind` is `:list`/`:vector`/`:map`/`:set`/`:wrap` (quote, deref, …) for
   containers and `:kw`/`:sym`/`:lit` for tokens; `:refs` lists the symbol nodes by NAME
   (namespace dropped). `opts` may carry rewrite-clj's `:auto-resolve` fn so `::k` reads as
   it does in the classifier."
  ([src] (index-form src nil))
  ([src {:keys [auto-resolve]}]
   (when-let [root (try (if auto-resolve
                          (z/of-string src {:auto-resolve auto-resolve})
                          (z/of-string src))
                        (catch Exception _ nil))]
     (when-let [[nodes _] (add-node [] root nil 0)]
       {:nodes nodes
        :refs  (reduce (fn [m {:keys [id kind val]}]
                         (if (= :sym kind) (update m (name val) (fnil conj []) id) m))
                       {} nodes)}))))

(defn literal-keywords
  "Returns the set of keywords written anywhere in indexed form `index`."
  [index]
  (into #{} (comp (filter #(= :kw (:kind %))) (map :val)) (:nodes index)))

;;; ----------------------------------------------------------------------------
;;; Structural diff (the origins of a changed var)
;;; ----------------------------------------------------------------------------

(defn- signature
  "Returns a value equal for structurally equal sub-forms of `nodes` rooted at `id`."
  [nodes id]
  (let [{:keys [kind kids val]} (nodes id)]
    (if kids [kind (mapv #(signature nodes %) kids)] [kind val])))

(defn changed-nodes
  "Returns the ids of the nodes of `new-index` that differ from `old-index` — the smallest
   sub-forms that were edited, added, or sit where something was removed. Two containers of
   the same kind are aligned by their common prefix and suffix; what lies between is changed.
   When only a deletion separates them the container itself is returned."
  [old-index new-index]
  (let [old (:nodes old-index)
        nu  (:nodes new-index)
        sig (memoize (fn [side id] (signature (if (= :old side) old nu) id)))]
    (letfn [(diff [o n]
              (let [on (old o) nn (nu n)]
                (cond
                  (= (sig :old o) (sig :new n)) []
                  (or (not= (:kind on) (:kind nn)) (nil? (:kids on)) (nil? (:kids nn))) [n]
                  :else
                  (let [ok (:kids on) nk (:kids nn)
                        same? (fn [a b] (= (sig :old a) (sig :new b)))
                        pre  (count (take-while true? (map same? ok nk)))
                        ok'  (subvec ok pre) nk' (subvec nk pre)
                        suf  (count (take-while true? (map same? (rseq ok') (rseq nk'))))
                        om   (subvec ok' 0 (- (count ok') suf))
                        nm   (subvec nk' 0 (- (count nk') suf))]
                    (cond
                      (empty? nm) [n]                                   ; something was removed here
                      (= (count om) (count nm)) (into [] (mapcat diff om nm))
                      :else nm)))))]
      (if (and (seq old) (seq nu)) (diff 0 0) []))))

;;; ----------------------------------------------------------------------------
;;; Form vocabulary
;;; ----------------------------------------------------------------------------

(def default-function-macros
  "Names of defining forms with a `defn` shape — `(head name? [params] body…)`, possibly
   multi-arity — whose LAST body form is the value and whose other body forms are statements.
   A defining macro not listed here is treated as opaque (everything in it reaches its value)."
  #{"defn" "defn-" "fn" "fn*" "defmacro" "defmethod" "defresolver" ">defn" ">defn-" "bound-fn"})

(def ^:private method-holders
  "Forms whose list children `(name [params] body…)` are method implementations."
  #{"defrecord" "deftype" "extend-type" "extend-protocol" "reify" "proxy" "defprotocol" "extend"})

(def ^:private let-heads
  #{"let" "let*" "loop" "loop*" "for" "doseq" "dotimes" "binding" "with-redefs" "with-bindings"
    "with-open" "with-local-vars" "if-let" "when-let" "if-some" "when-some" "when-first" "go-loop"})

(def ^:private conditional-let-heads #{"if-let" "when-let" "if-some" "when-some" "when-first"})
(def ^:private dynamic-binding-heads #{"binding" "with-redefs" "with-bindings"})
(def ^:private no-value-heads #{"doseq" "dotimes"})
(def ^:private do-heads #{"do" "locking" "future" "delay" "go" "thread" "dosync" "io!" "lazy-seq" "time"})
(def ^:private thread-heads #{"->" "->>" "some->" "some->>" "doto"})
(def ^:private cond-thread-heads #{"cond->" "cond->>"})

(def ^:private preserving-heads
  "Core collection builders that leave their OTHER entries untouched: a tainted argument
   taints the result, not the keys written beside it."
  #{"assoc" "merge" "conj" "into" "concat" "cons" "vector" "list" "list*" "hash-map" "array-map"
    "vec" "seq" "doall" "identity" "not-empty" "dissoc" "assoc!" "conj!" "persistent!" "lazy-cat"
    "with-meta" "vary-meta"})

(def ^:private pair-heads #{"assoc" "assoc!" "hash-map" "array-map"})

(def ^:private void-heads
  "Core calls made for their effect, whose value is nothing: what is handed to them goes no
   further in the form."
  #{"println" "print" "prn" "pr" "printf" "tap>"})

(def ^:private mutable-constructors
  #{"atom" "volatile!" "transient" "ref" "agent" "promise" "object-array" "make-array" "new"})

(defn- let-head? [nm] (boolean (and nm (or (let-heads nm) (str/ends-with? nm "let")))))

;;; ----------------------------------------------------------------------------
;;; Flow
;;; ----------------------------------------------------------------------------

(defn- head-name
  "Returns the NAME (namespace dropped) of the symbol heading list node `node`, or nil."
  [nodes node]
  (when (= :list (:kind node))
    (let [h (some-> node :kids first nodes)]
      (when (= :sym (:kind h)) (name (:val h))))))

(defn- params-index
  "Returns the child index of the parameter vector of list node `g` when `g` is function-like,
   `:multi` when it is a multi-arity function form, else nil. Function-like: headed by one of
   `fn-macros`; an arity clause `([params] body…)` of one; or a method implementation
   `(name [params] body…)` directly inside a `defrecord`/`extend-type`/`reify`/…"
  [nodes g fn-macros]
  (when (= :list (:kind g))
    (let [kids   (mapv nodes (:kids g))
          hn     (head-name nodes g)
          parent (some-> (:parent g) nodes)
          pn     (when parent (head-name nodes parent))
          vec-at (fn [from] (some #(when (and (>= (:idx %) from) (= :vector (:kind %))) (:idx %)) kids))]
      (cond
        (and hn (contains? fn-macros hn) (not (:lambda? g)))
        (or (vec-at (if (= "defmethod" hn) 3 1)) :multi)

        (and (= :vector (:kind (first kids))) parent (contains? fn-macros pn)) 0

        (and hn parent (contains? method-holders pn) (= :vector (:kind (second kids)))) 1))))

(defn- binding-vector?
  "True when vector node `v` is the binding vector of a `let`-like form (or a `:let` modifier
   inside one)."
  [nodes v]
  (and (= :vector (:kind v))
       (when-let [g (some-> (:parent v) nodes)]
         (or (and (= :list (:kind g)) (= 1 (:idx v)) (let-head? (head-name nodes g)))
             (and (binding-vector? nodes g)
                  (pos? (:idx v))
                  (= :let (:val (nodes ((:kids g) (dec (:idx v)))))))))))

(defn- descendants-of
  "Returns the nodes of the subtree rooted at `id` (inclusive), depth-first."
  [nodes id]
  (tree-seq :kids #(map nodes (:kids %)) (nodes id)))

(defn- mutable-locals
  "Returns the names of locals bound to a mutable container (`(atom …)`, `(transient …)`,
   a constructor call) in a `let`-like form — the ones a call can change behind their name."
  [nodes]
  (into #{}
        (mapcat (fn [v]
                  (when (binding-vector? nodes v)
                    (for [[p i] (partition 2 (:kids v))
                          :let [pat (nodes p) init (nodes i) hn (head-name nodes init)]
                          :when (and (= :sym (:kind pat)) hn
                                     (or (mutable-constructors hn) (str/ends-with? hn ".")))]
                      (name (:val pat))))))
        nodes))

(defn- local-inits
  "Returns `{name [init-node-id]}`: for every local a `let`-like form binds, the expression(s)
   it is bound to (a destructuring pattern maps each of its names to the whole init)."
  [nodes]
  (reduce
   (fn [m v]
     (if (binding-vector? nodes v)
       (reduce (fn [m [p i]]
                 (reduce (fn [m n] (if (and (= :sym (:kind n)) (not= '& (:val n)))
                                     (update m (name (:val n)) (fnil conj []) i)
                                     m))
                         m (descendants-of nodes p)))
               m (partition 2 (:kids v)))
       m))
   {} nodes))

(defn- flow
  "Propagates taint from `origins` (`[[node-id state] …]`, state `:opaque`|`:contained`) to a
   fixpoint, starting with `init-keys` already marked. Returns
   `{:keys #{kw} :return state|nil :calls #{symbol}}`."
  [{:keys [nodes refs]} origins init-keys fn-macros sink-names void-calls]
  (let [acc      (volatile! {:keys (set init-keys) :return nil :calls #{}})
        mutable  (mutable-locals nodes)
        inits    (local-inits nodes)
        fed      (volatile! #{})
        tainted  (volatile! #{})
        queue    (volatile! (vec origins))
        push!    (fn [id state] (vswap! queue conj [id state]))
        node     (fn [id] (when id (nodes id)))
        kid      (fn [p i] (when (and (>= i 0) (< i (count (:kids p)))) (nodes ((:kids p) i))))
        last?    (fn [p c] (= (:idx c) (dec (count (:kids p)))))
        ;; only attribute keywords are of interest: qualified, and not a `:x/keys` destructuring
        mark!    (fn [k] (when (and (qualified-keyword? k) (not= "keys" (name k)))
                           (vswap! acc update :keys conj k)))
        ;; every keyword that FEEDS expression `p`: those written under it, and those under
        ;; the expressions its locals are bound to
        under!   (fn under! [p]
                   (when-not (contains? @fed (:id p))
                     (vswap! fed conj (:id p))
                     (doseq [n (descendants-of nodes (:id p))]
                       (case (:kind n)
                         ;; a keyword heading a list is a lookup: it reads, it is not written
                         :kw  (when-not (and (zero? (:idx n)) (= :list (:kind (node (:parent n)))))
                                (mark! (:val n)))
                         :sym (doseq [i (get inits (name (:val n)))] (under! (nodes i)))
                         nil))))
        call!    (fn [sym] (when (symbol? sym) (vswap! acc update :calls conj sym)))
        calls-under! (fn [p]
                       (doseq [n (descendants-of nodes (:id p))
                               :when (= :list (:kind n))
                               :let [h (kid n 0)]
                               :when (= :sym (:kind h))]
                         (call! (:val h))))
        ret!     (fn [state] (vswap! acc update :return #(if (or (= :opaque %) (= :opaque state)) :opaque state)))
        taint-sym! (fn [nm state]
                     (when-not (contains? @tainted [nm state])
                       (vswap! tainted conj [nm state])
                       (doseq [id (get refs nm)] (push! id state))))
        taint-pattern! (fn [pat state]
                         (if (= :sym (:kind pat))
                           (taint-sym! (name (:val pat)) state)
                           (doseq [n (descendants-of nodes (:id pat))
                                   :when (and (= :sym (:kind n)) (not= '& (:val n)))]
                             (taint-sym! (name (:val n)) :opaque))))
        taint-params! (fn [g pv]
                        (when (number? pv) (taint-pattern! (kid g pv) :opaque)))
        control! (fn [p] (under! p) (calls-under! p) (push! (:id p) :opaque))
        ;; an unknown call: its arguments mix, the functions it is handed may receive the taint
        mix!     (fn [p c]
                   (under! p)
                   ;; the callee is handed the taint — unless the taint IS the callee (a stale
                   ;; function's result comes back from it; nothing perturbed goes in)
                   (when (pos? (:idx c)) (call! (:val (kid p 0))))
                   (doseq [s (map nodes (:kids p))
                           :when (and (not= (:id s) (:id c)) (pos? (:idx s)))]
                     (case (:kind s)
                       :sym  (do (call! (:val s))
                                 (when (mutable (name (:val s))) (taint-sym! (name (:val s)) :opaque)))
                       :list (let [hn (head-name nodes s)]
                               (cond
                                 (:lambda? s) (doseq [nm ["%" "%1" "%2" "%3" "%&"]] (taint-sym! nm :opaque))
                                 (#{"fn" "fn*"} hn)
                                 (let [pv (params-index nodes s fn-macros)]
                                   (if (= :multi pv)
                                     (doseq [clause (map nodes (:kids s)) :when (= :list (:kind clause))]
                                       (taint-params! clause 0))
                                     (taint-params! s pv)))
                                 (#{"partial" "comp" "juxt"} hn)
                                 (doseq [a (rest (map nodes (:kids s))) :when (= :sym (:kind a))]
                                   (call! (:val a)))))
                       nil))
                   (push! (:id p) :opaque))
        body!    (fn [p c state] (when (last? p c) (push! (:id p) state)))
        thread!  (fn [p c state later]
                   (let [mixing (remove (fn [s] (and (= :list (:kind s))
                                                     (preserving-heads (head-name nodes s))))
                                        later)]
                     (if (empty? mixing)
                       (push! (:id p) state)
                       (do (under! p)
                           (doseq [s mixing]
                             (call! (:val (if (= :list (:kind s)) (kid s 0) s))))
                           (push! (:id p) :opaque)))))
        ;; the value of function-like `g` (its last body form) flows to wherever `g` is used
        fn-value! (fn [g state]
                    (if (nil? (:parent g)) (ret! state) (push! (:id g) state)))
        step-list
        (fn [p c state]
          (let [hn (head-name nodes p)
                i  (:idx c)
                pv (params-index nodes p fn-macros)]
            (cond
              ;; function-like: statements are discarded, the last body form is the value
              (= :multi pv)   (if (= :list (:kind c)) (fn-value! p state) (when (nil? (:parent p)) (ret! :opaque)))
              (number? pv)    (cond
                                (> i pv) (when (last? p c) (fn-value! p state))
                                (= i pv) nil
                                :else    (when (nil? (:parent p)) (ret! :opaque)))
              ;; a top-level form of a shape we do not know: a plain call or an unknown defining
              ;; macro mixes its arguments; either way everything reaches its value
              ;; (`(reg! :evt/paid (fn …))`: the key it is registered under and the registrar
              ;; get the taint; the keys written elsewhere inside the form do not)
              (nil? (:parent p)) (do (when-not (or (#{"def" "defonce"} hn) (method-holders hn))
                                       (doseq [s (map nodes (:kids p))
                                               :when (and (pos? (:idx s)) (not= (:id s) (:id c)))]
                                         (case (:kind s)
                                           :kw  (mark! (:val s))
                                           :sym (call! (:val s))
                                           nil))
                                       (when (pos? i) (call! (:val (kid p 0)))))
                                     (ret! :opaque))
              (= "quote" hn)  (push! (:id p) state)
              ;; a call made for its effect (printing, logging): nothing comes back from it
              (let [h (kid p 0)]
                (and (= :sym (:kind h))
                     (or (and (void-heads hn) (nil? (namespace (:val h))))
                         (contains? void-calls (str (:val h))))))
              nil
              (let-head? hn)  (when (>= i 2)
                                (when-not (no-value-heads hn) (body! p c state)))
              (do-heads hn)   (body! p c state)
              (= "try" hn)    (push! (:id p) state)
              (= "catch" hn)  (when (>= i 3) (body! p c state))
              (= "finally" hn) nil
              (#{"when" "when-not"} hn) (if (= 1 i) (control! p) (body! p c state))
              (#{"if" "if-not"} hn)     (if (= 1 i) (control! p) (push! (:id p) state))
              (= "cond" hn)   (if (odd? i) (control! p) (push! (:id p) state))
              (= "case" hn)   (if (or (= 1 i) (and (even? i) (not (last? p c))))
                                (control! p)
                                (push! (:id p) state))
              (= "condp" hn)  (control! p)
              (thread-heads hn)
              (thread! p c state (filter #(> (:idx %) i) (map nodes (:kids p))))
              (cond-thread-heads hn)
              (cond
                (= 1 i)   (thread! p c state (filter #(and (> (:idx %) 1) (odd? (:idx %))) (map nodes (:kids p))))
                (even? i) (control! p)
                :else     (thread! p c state (filter #(and (> (:idx %) i) (odd? (:idx %))) (map nodes (:kids p)))))
              (and (preserving-heads hn) (pos? i))
              (let [left (kid p (dec i))]
                (if (and (pair-heads hn) (= :kw (:kind left)) (>= i 2))
                  (do (mark! (:val left)) (push! (:id p) :contained))
                  (push! (:id p) state)))
              ;; a write sink stores what it is given: a literal whose taint is confined to
              ;; some keys perturbs those keys, not the ones written beside them
              (and (= :contained state) (contains? sink-names hn))
              (do (call! (:val (kid p 0))) (push! (:id p) :opaque))
              :else (mix! p c))))
        step
        (fn [c state]
          (if-let [p (node (:parent c))]
            (case (:kind p)
              :wrap (push! (:id p) state)
              :set  (push! (:id p) state)
              :map  (if (odd? (:idx c))
                      (let [k (kid p (dec (:idx c)))]
                        (if (= :kw (:kind k))
                          (do (mark! (:val k)) (push! (:id p) :contained))
                          (push! (:id p) state)))
                      (do (under! p) (push! (:id p) :opaque)))
              :vector (cond
                        (binding-vector? nodes p)
                        (when (odd? (:idx c))
                          (let [pat (kid p (dec (:idx c)))
                                g   (node (:parent p))
                                hn  (head-name nodes g)]
                            (if (= :kw (:kind pat))
                              (when (#{:when :while} (:val pat)) (control! g))
                              (do (taint-pattern! pat state)
                                  ;; a rebound var is handed the value, like a mutated atom
                                  (when (and (dynamic-binding-heads hn) (= :sym (:kind pat)))
                                    (call! (:val pat)))
                                  (when (or (conditional-let-heads hn) (dynamic-binding-heads hn))
                                    (control! g))))))
                        ;; a parameter vector binds; nothing flows out of it
                        (some-> (node (:parent p)) (#(params-index nodes % fn-macros)) (= (:idx p))) nil
                        :else (push! (:id p) state))
              :list (step-list p c state)
              nil)
            ;; `c` is the top-level form itself
            (ret! :opaque)))]
    (loop [seen #{}]
      (when-let [[id state :as item] (peek @queue)]
        (vswap! queue pop)
        (if (contains? seen item)
          (recur seen)
          (do (step (nodes id) state)
              (recur (conj seen item))))))
    @acc))

;;; ----------------------------------------------------------------------------
;;; Origins
;;; ----------------------------------------------------------------------------

(defn- keyword-origins
  "Returns `{:ids [node-id] :syms [name] :read #{kw}}` — where the keywords `ks` are READ in
   the form: every occurrence that is not a map key (a map key WRITES the keyword), and the
   locals a destructuring binds from one (`{x :a/b}`, `{:a/keys [b]}`, `{:keys [a/b]}`).
   `:read` are the keywords with a DIRECT read site — a lookup / call argument or a
   destructuring. A keyword that only appears inside a data literal (a declared input, a
   query vector) is consumed somewhere this form does not show."
  [nodes ks]
  (reduce
   (fn [acc {:keys [id kind val parent idx]}]
     (if (not= :kw kind)
       acc
       (let [p     (when parent (nodes parent))
             sib   (fn [d] (let [j (+ idx d)]
                             (when (and p (>= j 0) (< j (count (:kids p)))) (nodes ((:kids p) j)))))
             key?  (and p (= :map (:kind p)) (even? idx))]
         (cond
           ;; {:ns/keys [a b]} / {:keys [ns/a]} destructuring
           (and key? (= "keys" (name val)) (= :vector (:kind (sib 1))))
           (reduce (fn [acc s]
                     (let [s (nodes s)]
                       (let [k (when (#{:sym :kw} (:kind s))
                                 (keyword (or (namespace (:val s)) (namespace val)) (name (:val s))))]
                         (if (and k (contains? ks k))
                           (-> acc (update :syms conj (name (:val s))) (update :read conj k))
                           acc))))
                   acc (:kids (sib 1)))

           (not (contains? ks val)) acc
           key? acc
           ;; {local :a/b} destructuring
           (and p (= :map (:kind p)) (= :sym (:kind (sib -1))))
           (-> acc (update :syms conj (name (:val (sib -1)))) (update :ids conj id) (update :read conj val))
           :else (cond-> (update acc :ids conj id)
                   (and p (= :list (:kind p))) (update :read conj val))))))
   {:ids [] :syms [] :read #{}}
   nodes))

(defn- param-names
  "Returns the names bound by the parameter vector(s) of the top-level form, or nil when it
   is not function-like."
  [nodes fn-macros]
  (let [root (nodes 0)
        pv   (params-index nodes root fn-macros)
        syms (fn [g i] (for [n (descendants-of nodes ((:kids g) i))
                             :when (and (= :sym (:kind n)) (not= '& (:val n)))]
                         (name (:val n))))]
    (cond
      (number? pv)  (syms root pv)
      (= :multi pv) (mapcat (fn [c] (when (and (= :list (:kind c)) (seq (:kids c))
                                               (= :vector (:kind (nodes (first (:kids c))))))
                                      (syms c 0)))
                            (map nodes (:kids root))))))

(defn dependence
  "Returns what the perturbation described by `origins` reaches inside indexed form `index`:

     `{:found? bool :keys #{kw} :return :opaque|:contained|nil :calls #{symbol}}`

   `origins` is a map of any of:
     * `:nodes`    — node ids that changed (`changed-nodes`),
     * `:symbols`  — NAMES (strings) of stale callees / mutated state the form references,
     * `:keywords` — perturbed keywords the form reads,
     * `:params?`  — the form's own parameters (a caller hands it a perturbed value).

   `:keys` are the keywords whose written value depends on an origin. `:return` is non-nil
   when an origin reaches the form's value — `:contained` when only under the marked keys of a
   literal map, `:opaque` when it may be anywhere in the value. `:calls` are the symbols, as
   written, of the functions handed a perturbed argument. `:found?` is false when SOME origin
   could not be located in the form (a callee referenced through a macro, a keyword with no
   direct read site, a form without parameters); the caller must then assume the perturbation
   flows everywhere.

   `opts`: `:function-macros` — names of the defining forms with a `defn` shape (default
   `default-function-macros`); `:sink-names` — names of the write sinks (`transact`, …), which
   store their arguments as given instead of mixing them; `:void-calls` — the symbols, AS
   WRITTEN in this form (`\"log/info\"`), of functions called only for their effect: what they
   are handed goes no further, and a reference to one carries nothing (the core printing
   functions are built in)."
  ([index origins] (dependence index origins nil))
  ([{:keys [nodes refs] :as index} {:keys [symbols keywords params?] ids :nodes} {:keys [function-macros sink-names void-calls]}]
   (let [fn-macros (or function-macros default-function-macros)
         kw-orig   (when (seq keywords) (keyword-origins nodes (set keywords)))
         params    (when params? (param-names nodes fn-macros))
         names     (concat symbols (:syms kw-orig) params)
         ;; a changed node carries its own content; a changed map KEY perturbs that key only
         key-node? (fn [id] (let [{:keys [kind parent idx]} (nodes id)]
                              (and (= :kw kind) parent (= :map (:kind (nodes parent))) (even? idx))))
         inside    (into #{}
                         (comp (mapcat #(descendants-of nodes %)) (filter #(= :kw (:kind %))) (map :val))
                         ids)
         starts    (-> []
                       (into (map (fn [id] (if (key-node? id)
                                             [(:parent (nodes id)) :contained]
                                             [id :opaque])))
                             ids)
                       (into (map (fn [id] [id :opaque])) (:ids kw-orig))
                       (into (mapcat (fn [nm] (map (fn [id] [id :opaque]) (get refs nm)))) names))
         located?  (and (seq starts)
                        (every? #(seq (get refs %)) symbols)
                        (every? (:read kw-orig #{}) keywords)
                        (or (not params?) (seq params)))]
     (if-not located?
       {:found? false :keys #{} :return nil :calls #{}}
       (assoc (flow index starts inside fn-macros (or sink-names #{}) (or void-calls #{})) :found? true)))))

;;; ----------------------------------------------------------------------------
;;; What a form hands to a named function
;;; ----------------------------------------------------------------------------

(defn keywords-handed-to
  "Returns the keywords indexed form `index` writes into what it HANDS to a call of one of
   `heads` (function names, namespace dropped): every keyword inside such a call's arguments,
   inside the expression a local named there is bound to (one step), and, for a call inside a
   threading form (`->`, `cond->`, `doto` …), inside the forms that thread into it. nil when
   the form makes no such call (through `apply`, a macro, a function value), so the caller
   cannot be scoped and must assume it hands everything it constructs."
  [{:keys [nodes]} heads]
  (let [calls  (filter #(contains? heads (head-name nodes %)) nodes)
        inits  (local-inits nodes)
        kws    (fn [id] (into #{} (comp (filter #(= :kw (:kind %))) (map :val)) (descendants-of nodes id)))
        via    (fn [id] (concat (kws id)
                                (for [s (descendants-of nodes id)
                                      :when (= :sym (:kind s))
                                      init (get inits (name (:val s)))
                                      k (kws init)]
                                  k)))
        before (fn [c] (when-let [p (some-> (:parent c) nodes)]
                         (when (or (thread-heads (head-name nodes p)) (cond-thread-heads (head-name nodes p)))
                           (for [k (rest (:kids p)) :when (< (:idx (nodes k)) (:idx c))] k))))]
    (when (seq calls)
      (into #{}
            (mapcat (fn [c] (mapcat via (concat (rest (:kids c)) (before c)))))
            calls))))

