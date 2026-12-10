(ns blast-radius.forms
  "Top-level forms that are NOT var definitions (design §32.1).

   The pipeline's unit is the var: a change is a changed var, a call edge runs var -> var, a
   keyword is read or produced by a var. But Clojure code also lives in top-level forms that
   define no var of their own and run for their SIDE EFFECT at load time:

     (defmethod area :shape/circle [s] …)        ; adds a dispatch target to a multimethod
     (extend-type String Store (put! [s v] …))   ; adds a dispatch target to protocol fns
     (reg-handler! :evt/paid (fn [db] …))        ; registers a function with a dispatcher
     (s/def ::total pos-int?)                    ; registers a definition under a keyword

   clj-kondo reports the calls and keywords inside such a form with no enclosing var, so a
   change to one was either attributed to a var that does not exist or not seen at all, and
   whatever the form reads or writes was invisible. This namespace gives every such form a
   stable PSEUDO-VAR, so the rest of the pipeline treats it like any other var:

     * `top-level-forms` / `named-forms` — parse a file's top-level forms and name them. The
       SAME naming is used by change detection (`blast-radius.changed`, which sees only source
       text at two refs) and by graph construction (`augment`), so a changed form is a seed
       that is actually in the graph.
     * `augment` — adds the pseudo-vars to a normalized analysis and re-attributes the
       var-usages clj-kondo left without a caller (also those inside `defrecord`/`deftype`
       bodies) to their enclosing var.
     * `dispatch-edges` — the call edges dispatch creates: multimethod -> each `defmethod`,
       protocol method -> each implementing site, configured dispatcher -> each registration.
       A dispatcher CALLS what is registered with it, so changing, adding or removing a
       registration makes the dispatcher's callers stale."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [rewrite-clj.zip :as z]))

;; ---------------------------------------------------------------------------
;; parsing + naming
;; ---------------------------------------------------------------------------

(def ^:private skipped-heads
  "Top-level heads that neither define nor register anything a change could couple through."
  #{"in-ns" "comment" "declare" "require" "use" "import" "refer-clojure" "set!"})

(def ^:private extend-heads #{"extend-type" "extend-protocol" "extend"})

(defn- def-like?
  "True when head symbol `head` names a var-defining form (`def…` / `>def…`) other than
   `defmethod`, which registers a method on an existing var instead of defining one."
  [head]
  (let [n (name head)]
    (and (not= "defmethod" n)
         (or (str/starts-with? n "def") (str/starts-with? n ">def")))))

(defn- sanitize
  "Returns source text `s` reduced to characters that are legal inside an EDN symbol name, so a
   pseudo-var symbol survives being written to and read back from `blast-radius.edn`."
  [s]
  (let [t (-> (str s)
              (str/replace #"^[:'#^`~@]+" "")
              (str/replace #"[^A-Za-z0-9*+!\-_?=.]" "."))]
    (subs t 0 (min 48 (count t)))))

(defn top-level-forms
  "Returns `[{:head sym :def-name sym? :arg-strs [s1 s2] :arg1-literal? bool :row :end-row
   :src}]` for every top-level LIST form in `src-string` whose head is a symbol, in file order.
   `:arg-strs` are the source text of the first two arguments (used for naming, so no reader
   resolution is involved); `:def-name` is the second element when it is a plain symbol.
   Returns [] when the source is blank or does not parse."
  [src-string]
  (if (str/blank? src-string)
    []
    (try
      (loop [loc (z/of-string src-string {:track-position? true})
             acc (transient [])]
        (if (or (nil? loc) (z/end? loc))
          (persistent! acc)
          (let [head-loc (when (z/list? loc) (z/down loc))
                head     (when head-loc (try (z/sexpr head-loc) (catch Exception _ nil)))]
            (recur (z/right loc)
                   (if (symbol? head)
                     (let [a1  (z/right head-loc)
                           a2  (some-> a1 z/right)
                           nm  (when a1 (try (z/sexpr a1) (catch Exception _ nil)))
                           m   (meta (z/node loc))]
                       (conj! acc {:head          head
                                   :def-name      (when (symbol? nm) nm)
                                   :arg-strs      [(some-> a1 z/string) (some-> a2 z/string)]
                                   :arg1-literal? (boolean (and a1 (= :token (z/tag a1))))
                                   :row           (:row m)
                                   :end-row       (:end-row m)
                                   :src           (z/string loc)}))
                     acc)))))
      (catch Exception _ []))))

(defn- base-name
  "Returns the var-name string for top-level `form`, or nil when the form is skipped.

     * a var definition                 -> the name it defines (what clj-kondo reports)
     * `(defmethod m dispatch …)`       -> `defmethod<m><dispatch>`
     * `(extend-type T …)` etc.         -> `extend-type<T>`
     * `(ns …)`                         -> `ns`
     * any other call `(head arg …)`    -> `head<arg>` when the first argument is a literal
                                           token (a registration key), else `head`"
  [{:keys [head def-name arg-strs arg1-literal?]}]
  (let [h      (name head)
        [a b]  arg-strs
        tagged (fn [& xs] (apply str (sanitize (str head)) (map #(str "<" (sanitize %) ">") xs)))]
    (cond
      (contains? skipped-heads h)          nil
      (= "ns" h)                           "ns"
      (and (def-like? head) def-name)      (name def-name)
      (= "defmethod" h)                    (tagged a b)
      (contains? extend-heads h)           (tagged a)
      (and a arg1-literal?)                (tagged a)
      :else                                (sanitize (str head)))))

(defn named-forms
  "Returns `forms` (from `top-level-forms`) that name something, each with `:name` (string),
   `:sym` (qualified by `the-ns` when given) and `:pseudo?` (false for a var definition).
   Two forms in one file that would share a pseudo name get an ordinal suffix (`…<2>`), so
   each registration is its own unit."
  [the-ns forms]
  (loop [[f & more] forms, seen {}, acc []]
    (if (nil? f)
      acc
      (if-let [base (base-name f)]
        (let [pseudo? (not (and (def-like? (:head f)) (:def-name f)))
              n       (inc (get seen base 0))
              nm      (if (and pseudo? (> n 1)) (str base "<" n ">") base)]
          (recur more (assoc seen base n)
                 (conj acc (assoc f :name nm :pseudo? pseudo?
                                  :sym (if the-ns (symbol (str the-ns) nm) (symbol nm))))))
        (recur more seen acc)))))

(defn ns-name-of
  "Returns the namespace symbol declared by the first `(ns …)` among `forms`, or nil."
  [forms]
  (some (fn [{:keys [head def-name]}] (when (= 'ns head) def-name)) forms))

;; ---------------------------------------------------------------------------
;; augmenting a normalized analysis
;; ---------------------------------------------------------------------------

(defn- ranges-by-file
  "Returns `{filename [var …]}` sorted so the innermost / primary definition of a row comes
   first (a `defrecord` defines `Rec`, `->Rec` and `map->Rec` over one range; the shortest
   name is the record itself)."
  [vars]
  (-> (group-by :filename vars)
      (update-vals (fn [vs] (vec (sort-by (juxt :row #(count (str (:name %)))) vs))))))

(defn- enclosing
  "Returns the var in `sorted-vars` whose `[:row :end-row]` contains `row`, preferring the
   tightest range, or nil."
  [sorted-vars row]
  (when row
    (reduce (fn [best {r :row e :end-row :as v}]
              (let [e (or e r)]
                (if (and r (<= r row e)
                         (or (nil? best)
                             (< (- e r) (- (or (:end-row best) (:row best)) (:row best)))))
                  v
                  best)))
            nil sorted-vars)))

(defn augment
  "Returns `normalized` (the output of `analysis/normalize`) with pseudo-vars added for the
   top-level forms that define no var, and with every caller-less var-usage attributed to the
   var (real or pseudo) whose row range encloses it.

   Only files that have such a usage are re-read (from `src-root`). Each pseudo-var is a var
   record `{:sym :ns :name :filename :row :end-row :defined-by :pseudo? true :arg-strs}`;
   `:defined-by` is the form's head, resolved to a fully-qualified symbol through the usage
   clj-kondo recorded for it (so alias, `:refer` and core heads all resolve)."
  [normalized src-root]
  (let [by-file   (ranges-by-file (:vars normalized))
        orphan?   (fn [{:keys [from-var filename row]}]
                    (and (nil? from-var) (nil? (enclosing (get by-file filename) row))))
        files     (into #{} (comp (filter orphan?) (keep :filename)) (:call-usages normalized))
        ;; resolve a form head from the usage recorded at the form's first row
        head-at   (reduce (fn [m {:keys [filename row callee to-ns]}]
                            (update m [filename row] (fnil assoc {}) (str callee) (symbol (str to-ns) (str callee))))
                          {}
                          (filter #(contains? files (:filename %)) (:call-usages normalized)))
        pseudo    (into []
                        (mapcat
                         (fn [filename]
                           (let [f     (io/file (str src-root) (str filename))
                                 forms (when (.exists f) (top-level-forms (slurp f)))
                                 the-ns (ns-name-of forms)
                                 known (get by-file filename)]
                             (for [{:keys [head row end-row sym pseudo? arg-strs] :as form} (named-forms the-ns forms)
                                   ;; a form clj-kondo defined a var inside is already covered
                                   :when (and the-ns
                                              (not= 'ns head)
                                              (not-any? (fn [{r :row}] (and r (<= row r (or end-row row)))) known))]
                               {:sym        sym
                                :ns         the-ns
                                :name       (symbol (name sym))
                                :filename   filename
                                :row        row
                                :end-row    (or end-row row)
                                :defined-by (get-in head-at [[filename row] (name head)] head)
                                :pseudo?    pseudo?
                                :arg-strs   arg-strs}))))
                        (sort files))
        all-files (ranges-by-file (into (vec (:vars normalized)) pseudo))
        attribute (fn [{:keys [from-var filename row] :as u}]
                    (if from-var
                      u
                      (if-let [v (enclosing (get all-files filename) row)]
                        (assoc u :from-var (:name v) :from (:ns v) :attributed? true)
                        u)))]
    (-> normalized
        (update :vars into pseudo)
        (update :call-usages #(mapv attribute %)))))

;; ---------------------------------------------------------------------------
;; dispatch edges
;; ---------------------------------------------------------------------------

(defn- caller-sym
  "Returns the calling var symbol of `usage`, or its namespace symbol for a usage no var
   encloses (the call graph's namespace-fallback node)."
  [{:keys [from from-var]}]
  (if from-var (symbol (str from) (str from-var)) (symbol (str from))))

(defn dispatch-edges
  "Returns `{:edges #{{:from dispatcher :to member :kind k}} :registrations #{usage}}` — the
   synthetic CALL edges that dynamic dispatch creates, read from an `augment`ed `normalized`:

     * `:multimethod` — `multimethod -> defmethod` for every `defmethod` (clj-kondo flags the
       usage and resolves the multimethod).
     * `:protocol`    — `protocol-method -> site` for every var that names a protocol (a
       `defrecord`/`deftype`/`extend-*`/`reify` implementing it — and, erring wide, anything
       else that mentions it), for each method of that protocol.
     * `:registered`  — `dispatcher -> site` for every call to a registrar listed in
       `(:dispatch-edges opts)` = `{registrar-fq-sym dispatcher-fq-sym}` (project-specific: a
       handler table's `reg!` -> its `dispatch!`; the caller keeps only edges between project
       vars, so a library's registry is coupled by its namespaced keys instead).

   `:registrations` are the `defmethod` usages themselves: the registration references the
   multimethod but does not depend on its behavior, so the caller should drop those usages
   instead of reading them as `defmethod -> multimethod` calls (which would make every method
   stale whenever a sibling changes)."
  [normalized {registrars :dispatch-edges}]
  (let [proto-methods (reduce (fn [m {:keys [protocol-ns protocol-name sym]}]
                                (cond-> m
                                  (and protocol-ns protocol-name)
                                  (update (symbol (str protocol-ns) (str protocol-name)) (fnil conj #{}) sym)))
                              {} (:vars normalized))
        registrars    (or registrars {})]
    (reduce
     (fn [acc {:keys [to-ns callee] :as u}]
       (let [target (symbol (str to-ns) (str callee))
             site   (caller-sym u)]
         (cond
           (:defmethod u)
           (-> acc
               (update :edges conj {:from target :to site :kind :multimethod})
               (update :registrations conj u))

           (contains? proto-methods target)
           (update acc :edges into
                   (keep (fn [m] (when (not= m site) {:from m :to site :kind :protocol})))
                   (get proto-methods target))

           (contains? registrars target)
           (update acc :edges conj {:from (get registrars target) :to site :kind :registered})

           :else acc)))
     {:edges #{} :registrations #{}}
     (:call-usages normalized))))
