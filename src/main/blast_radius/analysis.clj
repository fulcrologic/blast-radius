(ns blast-radius.analysis
  "Thin wrapper + cache over `clj-kondo.core/run!` (design §12).

   This namespace is the single in-process entry point for producing and consuming
   clj-kondo analysis. It NEVER shells out (§12): it calls `clj-kondo.core/run!`
   directly so the JVM analysis map can be reused without serialization round-trips.

   It also performs NO project scoping — restricting usages to the `dataico.*`
   call graph is the call-graph component's job (§27.2). Here we only run, read,
   write, and normalize the raw clj-kondo shape into the four flat collections the
   rest of the pipeline consumes."
  (:require
   [blast-radius.keyword-index :as kw-index]
   [clj-kondo.core :as kondo]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str]))

(defn run-analysis
  "Runs clj-kondo over `paths` (a seq of file/dir strings) and returns the full raw
   result map. The useful part is `(:analysis result)`.

   `options` is a map of:

     * `:paths`  - (required) the lint paths passed to clj-kondo's `:lint`.
     * `:config` - (optional) extra clj-kondo config, deep-merged AFTER the base
                   config that enables keyword analysis. Use it to widen analysis
                   (e.g. java/local usages); it should not need to disable keywords."
  [{:keys [paths config]}]
  (kondo/run!
   {:lint   paths
    :config (merge {:output {:analysis {:keywords true}}} config)}))

(defn- analysis-of
  "Returns the clj-kondo analysis map from `raw-or-analysis`, accepting either a full
   `run!` result (which nests it under `:analysis`) or an already-unwrapped analysis."
  [raw-or-analysis]
  (or (:analysis raw-or-analysis) raw-or-analysis))

(def default-sink-ns-aliases
  "Built-in I/O-wrapper namespace aliases (§706 macro-aliasing recognition). A project that
   wraps an I/O library behind its own namespace (same fn names) makes clj-kondo resolve calls
   to the WRAPPER rather than the underlying sink. Canonicalizing the wrapper callee namespace
   to the real API namespace lets sink matching (§20) and the per-var I/O profile see the true
   I/O boundary. The original (wrapper) namespace is kept in `:to-ns` so the call graph's
   project scoping (§27.2) is unaffected.

   These entries are the ones the tool was first calibrated with; a project adds its own
   through `.blast-radius.edn :sink-ns-aliases` (merged over these). A wrapper whose fn NAMES
   differ from the library's is registered in the project's sinks file instead."
  '{dataico.lib.datomic.api   datomic.api
    dataico.lib.datomic.utils datomic.api})

(defn normalize
  "Normalizes a clj-kondo `raw-or-analysis` (either a full `run!` result or its
   `:analysis` value) into the flat collections the pipeline consumes:

     * `:var-defs`     - `(:var-definitions analysis)`, each
                         `{:ns :name :row :end-row :filename :defined-by :lang}`.
     * `:vars`         - the same maps augmented with `:sym` `(symbol ns name)`.
     * `:call-usages`  - the call edges (var-usages with BOTH `:from` and `:to`). Each is
                         augmented so callers/callees are first-class:
                           - `:to`        the RESOLVED fully-qualified CALLEE symbol
                                          `(symbol canonical-callee-ns name)` — project
                                          I/O wrappers are canonicalized to their underlying
                                          API namespace (§706) so sinks match (§20).
                           - `:to-ns`     the original resolved callee NAMESPACE symbol
                                          (clj-kondo `:to`), preserved for call-graph
                                          project scoping (§27.2/§307).
                           - `:callee`    the bare callee var name symbol (clj-kondo `:name`).
                         `:from`/`:from-var` (caller ns / caller var) are passed through.
     * `:keywords`     - `(:keywords analysis)`, the qualified-keyword occurrences.
     * `:namespace-usages` - `(:namespace-usages analysis)`, passed through (the per-file
                         alias map `plugins/analyze-forms` resolves macro heads with).

   `opts`: `:sink-ns-aliases` — `{wrapper-ns underlying-ns}` merged over
   `default-sink-ns-aliases`."
  ([raw-or-analysis] (normalize raw-or-analysis {}))
  ([raw-or-analysis {:keys [sink-ns-aliases]}]
  (let [{:keys [var-definitions var-usages keywords namespace-usages]} (analysis-of raw-or-analysis)
        aliases  (merge default-sink-ns-aliases sink-ns-aliases)
        canonical-callee-ns (fn [to] (get aliases to to))
        var-defs (vec var-definitions)]
    {:var-defs    var-defs
     :namespace-usages (vec namespace-usages)
     :vars        (mapv (fn [{:keys [ns name] :as v}]
                          (assoc v :sym (symbol (str ns) (str name))))
                        var-defs)
     :call-usages (into []
                        (comp
                         (filter #(and (:from %) (:to %) (:name %)))
                         (map (fn [{:keys [to name] :as u}]
                                (assoc u
                                       :to-ns  to
                                       :callee name
                                       :to     (symbol (str (canonical-callee-ns to))
                                                       (str name))))))
                        var-usages)
     :keywords    (vec keywords)})))

(def ^:private last-analysis
  "The most recently read analysis, `[edn-file analysis]`. One entry only: a dataico analysis is
   several GB in memory, and `evaluate` reads one per commit."
  (atom nil))

(defn- cached-analysis
  "Reads a clj-kondo analysis EDN file (the `{:analysis …}` shape), reusing the last one read
   when it is the same file, so repeated reads of the ~400MB dataico EDN parse it once.
   Delegates the read to `keyword-index/read-analysis` for shape consistency."
  [edn-file]
  (let [[f a] @last-analysis]
    (if (= f edn-file)
      a
      (do (reset! last-analysis nil)
          (let [a (kw-index/read-analysis edn-file)]
            (reset! last-analysis [edn-file a])
            a)))))

(defn read-cached
  "Returns the clj-kondo analysis map stored in `edn-file` (the `{:analysis …}` EDN
   shape written by `write-cache!` / clj-kondo `:format :edn`). The read is memoized
   per process, so repeated calls for the same `edn-file` parse it only once."
  [edn-file]
  (cached-analysis edn-file))

(defn write-cache!
  "Writes `analysis` (a clj-kondo analysis map) to `file` as EDN in the clj-kondo
   `:format :edn` shape, i.e. wrapped as `{:analysis analysis}`, so it round-trips
   through `read-cached`."
  [file analysis]
  (io/make-parents file)
  (with-open [w (io/writer file)]
    (binding [*out* w]
      (pr {:analysis analysis})))
  file)

(defn tree-sha
  "Returns the git TREE object SHA for `ref` in `repo-root` (`git rev-parse <ref>^{tree}`),
   or nil. The TREE sha (not the commit sha) is the correct cache key: two commits with
   identical source trees share an analysis."
  [repo-root ref]
  (let [{:keys [exit out]} (shell/sh "git" "-C" (str repo-root) "rev-parse" (str ref "^{tree}"))]
    (when (zero? exit) (str/trim out))))

(defn materialized-tree-dir
  "Materializes `repo-root`'s `:paths` at git `ref` read-only into a temp dir (`git archive | tar`,
   no working-copy touch) and copies the project's `.clj-kondo` config (sans `.cache`) in, so the
   tree clj-kondo lints AND the source the pipeline re-reads (forms by `{:filename :row}`) are the
   EXACT ref-b source — rows match the analysis. Returns the temp dir path (idempotent: keyed by
   tree-sha). Use it as the `:src-root` for `analyze-forms`/IO so a HISTORICAL commit's forms are
   read from that commit, not whatever the working tree happens to be."
  [repo-root ref {:keys [paths] :or {paths ["src"]}}]
  (let [sha (tree-sha repo-root ref)
        tmp (str (System/getProperty "java.io.tmpdir") "/blast-radius-tree-" sha)
        sq  (fn [x] (str "'" (str/replace (str x) "'" "'\\''") "'"))]
    (io/make-parents (io/file tmp "x"))
    ;; ONE archive for all paths (a changed-file list can be hundreds of entries).
    (let [cmd (format "git -C %s archive %s -- %s | tar -x -C %s"
                      (sq repo-root) (sq ref) (str/join " " (map sq paths)) (sq tmp))
          {:keys [exit err]} (shell/sh "bash" "-c" (str "set -o pipefail; " cmd))]
      (when-not (zero? exit)
        (throw (ex-info (str "could not read ref `" ref "` (git archive failed): "
                             (first (str/split-lines (str/trim (str err)))))
                        {:ref ref :paths paths :err err}))))
    (let [kondo-cfg (io/file repo-root ".clj-kondo")]
      (when (.exists kondo-cfg)
        (shell/sh "bash" "-c"
                  (format "rm -rf '%s/.clj-kondo' && cp -R '%s' '%s/.clj-kondo' && rm -rf '%s/.clj-kondo/.cache'"
                          tmp (.getPath kondo-cfg) tmp tmp))))
    tmp))

(defn analyze-ref
  "Returns the clj-kondo analysis map for `repo-root` at git `ref`, analyzing the ACTUAL
   tree at that ref (faithful per-ref, fixing the HEAD-cache soundness gap) and CACHING the
   result keyed by TREE SHA.

   The tree is materialized read-only into a temp dir via `git archive | tar` — NO working
   copy is touched, so concurrent runs on different refs never collide. The expensive
   clj-kondo pass therefore runs once per distinct source tree; subsequent runs (same tree,
   e.g. comparing different merge-bases against the same HEAD) are cache hits.

   The lint runs via the NATIVE `clj-kondo` binary (shelled), not the JVM library: on a cold
   full-src tree the native binary is several-fold faster (≈100s vs >400s for the library), and
   its EDN output streams straight to the cache file (the JVM reads it back in well under a
   second). This intentionally trades the §12 'never shell out' stance for the cold-path speed
   the per-ref design needs; the result is cached, so the cost is paid once per tree.

   `opts`:
     * `:paths`        - repo-relative subtrees (or individual files) to analyze (default `[\"src\"]`).
     * `:cache-dir`    - where to store `analysis-<tree-sha>-<paths-hash>.edn` (default
                         `<repo-root>/.blast-radius`). The PATH SET is part of the key, so an
                         analysis of some paths never answers for an analysis of others.
     * `:kondo-bin`    - native clj-kondo binary (default `\"clj-kondo\"` on PATH)."
  [repo-root ref {:keys [paths cache-dir kondo-bin] :or {paths ["src"] kondo-bin "clj-kondo"}}]
  (let [sha   (tree-sha repo-root ref)
        cdir  (or cache-dir (str repo-root "/.blast-radius"))
        cfile (io/file cdir (str "analysis-" sha "-" (Integer/toHexString (hash (vec (sort paths)))) ".edn"))]
    (if (and sha (.exists cfile))
      (read-cached (.getPath cfile))
      (let [tmp  (materialized-tree-dir repo-root ref {:paths paths})
            part (io/file cdir (str (.getName cfile) ".part"))
            sq   (fn [x] (str "'" (str/replace (str x) "'" "'\\''") "'"))]
        (io/make-parents (.getPath cfile))
        ;; Native clj-kondo: its `:format :edn` output is itself `{:analysis … :findings …}`,
        ;; which `read-cached` (`(:analysis …)`) consumes directly. Run with cwd = the tree so
        ;; clj-kondo finds the copied `.clj-kondo` and emits repo-relative `:filename`s.
        ;; The output goes to a `.part` file and is moved into the cache only once it holds an
        ;; analysis, so a failed or interrupted lint can never poison the cache.
        (let [cmd (format "cd %s && %s --lint %s --config '{:output {:analysis {:keywords true} :format :edn}}' > %s"
                          (sq tmp) kondo-bin (str/join " " (map sq paths)) (sq (.getPath part)))
              {:keys [exit err]} (shell/sh "bash" "-c" cmd)]
          ;; clj-kondo exits non-zero (2/3) when it finds lint warnings — that is NOT a failure
          ;; for our analysis use; an output that is missing or carries no analysis is.
          (let [analysis (when (and (.exists part) (pos? (.length part)))
                           ;; Throwable: an OutOfMemoryError must not leave a 400MB `.part`
                           (try (kw-index/read-analysis part) (catch Throwable _ nil)))]
            (when-not (map? analysis)
              (.delete part)
              (throw (ex-info "clj-kondo analysis failed" {:exit exit :err err :ref ref :paths paths})))
            (.renameTo part cfile)
            analysis))))))
