(ns blast-radius.evaluate
  "Recall evaluation against the project's own git history (design §15.10 — measure recall
   on real change, not only on seeded fixtures).

   The tool has no ground truth for \"what did this change break\". History offers a PROXY:
   files that were changed in the SAME commit were, more often than not, changed together
   because one's change required the other's. So for each past commit that touched several
   source files, hide all but one file's changes, generate the blast radius of that one
   file's changed vars against the commit's tree, and ask: does it name the OTHER files the
   author actually had to touch?

     * directed recall — over every (seed file, co-changed file): the fraction named.
     * pair recall     — over every unordered co-changed pair: named from EITHER side. This
                         is the fairer number: a writer names its readers, never the reverse,
                         so a writer+reader commit is one hit and one expected miss directed.
     * radius size     — how many files each single-file radius names, absolute and as a
                         fraction of the project. Recall is only worth its cost.

   This is a RELATIVE instrument. Co-change has causes no static analysis sees (a rename
   sweep, a version bump, two unrelated fixes in one commit), so absolute recall is bounded
   well below 1 and says little alone. What it does give is a comparison: run it with a fix
   ablated or an optional rule on (`:fixes`, `:rules`, `:extra-rules`) and see what the change
   buys in recall and costs in radius — the calibration the opt-in rules are waiting for.
   The `:missed` files of each trial are where to look for a recall hole by hand.

   One clj-kondo analysis is needed per evaluated commit (cached by tree-SHA), so a first run
   over N commits costs N lints of the tree; re-runs with other settings reuse them."
  (:require
   [blast-radius.blast :as blast]
   [blast-radius.cli :as cli]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.pprint :as pprint]
   [clojure.string :as str]))

(defn- git-lines
  "Returns the non-blank stdout lines of `git <args>` run in `repo-root`; throws on failure."
  [repo-root & args]
  (let [{:keys [exit out err]} (apply shell/sh "git" (concat args [:dir (str repo-root)]))]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (str/join " " args) " failed: " (str/trim (str err))) {:exit exit})))
    (into [] (remove str/blank?) (str/split-lines out))))

(defn candidate-commits
  "Returns up to `n` non-merge commit SHAs reachable from `rev` (newest first) that have a
   parent — the candidates for evaluation."
  [repo-root rev n]
  (into []
        (comp (map #(str/split % #" "))
              (filter #(= 2 (count %)))            ; "<sha> <parent>": exactly one parent
              (map first)
              (take n))
        (git-lines repo-root "rev-list" "--parents" "--no-merges" (str rev))))

(defn- named-files
  "Returns the set of files the radius `result` names."
  [result]
  (into #{} (keep :file) (:candidates result)))

(defn- under-paths?
  "True when repo-relative `file` lies under one of the analyzed `paths`."
  [paths file]
  (boolean (some #(str/starts-with? (str file) (str (str/replace (str %) #"/+$" "") "/")) paths)))

(defn commit-trials
  "Returns the leave-one-file-in trials for one commit, given its `blast-inputs` `args` and the
   analyzed `paths`: one map per changed file `F` under `paths`,

     `{:seed-file F :seeds n :others #{file} :hit #{file} :missed #{file}
       :named-files n :named-couplings n}`

   where the radius was generated from `F`'s changed vars ALONE and `:others` are the other
   changed files the radius COULD name — those present in the analyzed tree. A changed file
   outside `paths` (tests, fixtures) is neither seeded nor expected; a DELETED file is seeded
   (its vanished supply is a perturbation) but never expected. Returns nil when that leaves
   fewer than two files."
  [args paths]
  (let [by-file  (group-by :file (filter #(and (:file %) (under-paths? paths (:file %))) (:changed args)))
        nameable (into #{} (keep :file) (vals (:io-profiles args)))
        files    (set (keys by-file))]
    (when (and (>= (count files) 2) (some nameable files))
      (into []
            (keep (fn [[file seeds]]
                    (let [others (into #{} (filter nameable) (disj files file))]
                      (when (seq others)
                        (let [result (blast/blast-radius (assoc args :changed (vec seeds)))
                              named  (named-files result)
                              hit    (into #{} (filter named) others)]
                          {:seed-file       file
                           :seeds           (count seeds)
                           :others          others
                           :hit             hit
                           :missed          (into #{} (remove hit) others)
                           :named-files     (count named)
                           :named-couplings (get-in result [:run :named-count])})))))
            (sort-by key by-file)))))

(defn- median
  "Returns the median of the numbers `xs`, or nil when empty."
  [xs]
  (when (seq xs)
    (let [v (vec (sort xs))
          n (count v)]
      (if (odd? n)
        (v (quot n 2))
        (/ (+ (v (dec (quot n 2))) (v (quot n 2))) 2.0)))))

(defn- ratio
  "Returns `num/den` as a double rounded to 3 places, or nil when `den` is zero."
  [num den]
  (when (pos? den)
    (/ (Math/round (* 1000.0 (/ (double num) den))) 1000.0)))

(defn summarize
  "Returns the aggregate of `commit-results` (`[{:commit :project-files :trials […]} …]`):

     `{:commits :trials :directed {:pairs :hit :recall} :pairs {:pairs :hit :recall}
       :named-files {:median :mean :max} :radius-fraction {:median :mean}}`"
  [commit-results]
  (let [used     (filter :trials commit-results)
        trials   (mapcat :trials used)
        directed (reduce + (map (comp count :others) trials))
        d-hit    (reduce + (map (comp count :hit) trials))
        pair-set (fn [{:keys [trials]} k]
                   (into #{} (mapcat (fn [t] (map #(hash-set (:seed-file t) %) (k t)))) trials))
        pairs    (reduce + (map #(count (pair-set % :others)) used))
        p-hit    (reduce + (map #(count (pair-set % :hit)) used))
        sizes    (map :named-files trials)
        fracs    (for [{:keys [project-files trials]} used, t trials :when (pos? (or project-files 0))]
                   (/ (double (:named-files t)) project-files))]
    {:commits         (count used)
     :trials          (count trials)
     :directed        {:pairs directed :hit d-hit :recall (ratio d-hit directed)}
     :pairs           {:pairs pairs :hit p-hit :recall (ratio p-hit pairs)}
     :named-files     {:median (median sizes)
                       :mean   (ratio (reduce + sizes) (count sizes))
                       :max    (when (seq sizes) (apply max sizes))}
     :radius-fraction {:median (some->> (median fracs) (* 1000.0) Math/round (#(/ % 1000.0)))
                       :mean   (ratio (reduce + fracs) (count fracs))}}))

(defn evaluate
  "Runs the co-change recall evaluation and returns

     `{:config {…} :summary {…} :commits [{:commit sha :project-files n :trials […]}
                                          {:commit sha :skipped reason} …]}`

   `opts` are `blast-radius.cli/run`'s (`:repo-root`, `:paths`, `:ns-prefixes`, `:fixes`,
   `:rules`, `:extra-rules`, … — project config is read from `.blast-radius.edn` as usual) plus:

     * `:rev`       - evaluate commits reachable from this rev (default `HEAD`).
     * `:commits`   - how many non-merge commits to consider (default 50).
     * `:max-files` - skip commits changing vars in more files than this (default 30): a
                      sweeping refactor's co-change is not coupling.

   Only files under the analyzed `:paths` take part. A commit is skipped (with a `:skipped`
   reason) when it changed vars in fewer than two of them, exceeds `:max-files`, or cannot be
   analyzed."
  [{:keys [repo-root rev commits max-files] :as opts}]
  (let [repo-root (or repo-root (System/getProperty "user.dir"))
        rev       (or rev "HEAD")
        n         (or commits 50)
        max-files (or max-files 30)
        run-opts  (-> opts
                      (dissoc :rev :commits :max-files :ref-a :ref-b)
                      (assoc :repo-root repo-root))
        results   (mapv
                   (fn [sha]
                     (try
                       (let [{:keys [args] merged :opts} (cli/blast-inputs (assoc run-opts :commit sha))
                             paths  (:paths merged)
                             files  (count (into #{}
                                                 (comp (keep :file) (filter #(under-paths? paths %)))
                                                 (:changed args)))
                             few    {:commit sha :skipped "fewer than two analyzed files with changed vars"}]
                         (cond
                           (< files 2)         few
                           (> files max-files) {:commit sha :skipped (str files " files changed (> :max-files " max-files ")")}
                           :else
                           (if-let [trials (seq (commit-trials args paths))]
                             {:commit        sha
                              :project-files (count (into #{} (keep :file) (vals (:io-profiles args))))
                              :trials        (vec trials)}
                             few)))
                       (catch Throwable t
                         {:commit sha :skipped (str "error: " (or (ex-message t) (.getName (class t))))})))
                   (candidate-commits repo-root rev n))]
    {:config  (-> (select-keys opts [:paths :ns-prefixes :fixes :rules :extra-rules :trust-list])
                  (assoc :rev rev :commits n :max-files max-files))
     :summary (assoc (summarize results) :considered (count results))
     :commits results}))

(defn command
  "`blast-radius evaluate [<rev>] [--commits n] [--max-files n] [--extra-rules a,b]
   [--out-file f.edn] [--repo-root dir]` — runs `evaluate`, prints the summary, and writes the
   full per-trial result as EDN when `--out-file` is given. Returns the result."
  [args]
  (let [positional (take-while #(not (str/starts-with? (str %) "--")) args)
        pairs      (into {}
                         (comp (partition-all 2)
                               (map (fn [[k v]] [(keyword (subs (str k) 2)) v])))
                         (drop (count positional) args))
        csv        (fn [s f] (into #{} (map (comp f str/trim)) (str/split s #",")))
        opts       (cond-> (cli/coerce-boundary-flags (dissoc pairs :out-file))
                     (first positional)    (assoc :rev (first positional))
                     (:commits pairs)      (update :commits parse-long)
                     (:max-files pairs)    (update :max-files parse-long)
                     (:extra-rules pairs)  (update :extra-rules csv keyword)
                     (:paths pairs)        (update :paths #(vec (csv % identity)))
                     (:ns-prefixes pairs)  (update :ns-prefixes #(vec (csv % identity))))
        result     (evaluate opts)]
    (binding [*print-namespace-maps* false]
      (when-let [out (:out-file pairs)]
        (io/make-parents out)
        (spit out (with-out-str (pprint/pprint result))))
      (pprint/pprint (select-keys result [:config :summary])))
    result))
