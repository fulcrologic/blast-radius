(ns blast-radius.demo
  "Runs the demo scenarios (`demo/scenarios.edn`) against the made-up `tally` app in `demo/`.

   Blast Radius compares two git refs, so the demo app is copied into a throwaway git
   repository (tagged `base`); each scenario is ONE edit committed on its own branch, and the
   radius of `base..<scenario>` is generated with the real pipeline (`blast-radius.cli/run`,
   native `clj-kondo`).

     clojure -M:demo                    # every scenario, one line each
     clojure -M:demo <name> [<name> …]  # these scenarios, in full
     clojure -M:demo --list             # names and one-line descriptions
     clojure -M:demo --sandbox DIR      # leave the repository (a branch per scenario) in DIR

   Each scenario states what it expects (`:expect`); the runner checks it, and
   `blast-radius.demo-test` fails when one stops holding."
  (:require
   [blast-radius.cli :as cli]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.set :as set]
   [clojure.string :as str])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(def ^:private project-entries
  "What of `demo/` is the app (everything else there is about the demo itself)."
  ["src" ".clj-kondo" ".blast-radius.edn"])

(defn demo-dir
  "Returns the `demo/` directory: the `blast-radius.demo.dir` system property, else `demo`
   under the working directory (or the working directory itself when run from inside it)."
  []
  (let [candidates [(some-> (System/getProperty "blast-radius.demo.dir") io/file)
                    (io/file "demo")
                    (io/file ".")]]
    (or (some #(when (and % (.exists (io/file % "scenarios.edn"))) (.getCanonicalFile %)) candidates)
        (throw (ex-info "cannot find demo/scenarios.edn - run from the repository root" {})))))

(defn scenarios
  "Returns the scenario maps of `demo/scenarios.edn`, in file order."
  []
  (edn/read-string (slurp (io/file (demo-dir) "scenarios.edn"))))

(defn- sh!
  [dir & args]
  (let [{:keys [exit out err]} (apply shell/sh (concat args [:dir (str dir)]))]
    (when-not (zero? exit)
      (throw (ex-info (str "command failed: " (str/join " " args) "\n" err) {:exit exit})))
    out))

(defn sandbox!
  "Copies the demo app into `dir` (default: a new temp directory), makes it a git repository
   with one commit tagged `base`, and returns the directory."
  ([] (sandbox! (str (Files/createTempDirectory "tally-demo" (make-array FileAttribute 0)))))
  ([dir]
   (let [from (demo-dir)
         dir  (io/file dir)]
     (when (.exists (io/file dir ".git"))
       (throw (ex-info (str dir " already holds a git repository") {})))
     (doseq [entry project-entries
             file  (file-seq (io/file from entry))
             :when (.isFile file)]
       (let [target (io/file dir (str (.relativize (.toPath from) (.toPath file))))]
         (io/make-parents target)
         (io/copy file target)))
     (spit (io/file dir ".gitignore") ".blast-radius/\n.clj-kondo/.cache/\n")
     (sh! dir "git" "init" "-q" "-b" "main" ".")
     (sh! dir "git" "config" "user.email" "demo@example.test")
     (sh! dir "git" "config" "user.name" "demo")
     (sh! dir "git" "add" "-A")
     (sh! dir "git" "commit" "-q" "-m" "tally: base")
     (sh! dir "git" "tag" "base")
     (str dir))))

(defn commit-scenario!
  "Commits `scenario`'s edits on a fresh branch named after it, off `base`."
  [repo {:keys [name edits]}]
  (sh! repo "git" "checkout" "-q" "-B" name "base")
  (doseq [[file old new] edits]
    (let [f   (io/file repo file)
          src (slurp f)]
      (when-not (str/includes? src old)
        (throw (ex-info (str name ": edit does not apply to " file ": " old) {})))
      (spit f (str/replace-first src old new))))
  (sh! repo "git" "commit" "-q" "-am" name))

(defn radius
  "Generates the blast radius of `scenario` in `repo` and returns the parsed result."
  [repo {:keys [name opts] :as scenario}]
  (commit-scenario! repo scenario)
  (let [out (str (io/file repo ".blast-radius" (str name ".edn")))]
    (io/make-parents out)
    (with-out-str
      (cli/run (merge {:repo-root repo :ref-a "base" :ref-b name :out-file out} opts)))
    (edn/read-string (slurp out))))

(defn affects
  "Returns `{target-sym affect}` for every coupling `result` names."
  [result]
  (into {} (for [c (:candidates result), a (:affects c)] [(:target-sym a) a])))

;; ---------------------------------------------------------------------------
;; expectations
;; ---------------------------------------------------------------------------

(defn check
  "Returns the checks `expect` makes of `result`, each `{:ok? bool :what string}`.

   `expect` keys (all optional):
     * `:changed`   — exactly these changed vars.
     * `:named`     — `{var {…}}`: each var is named; of the listed keys, `:via` and
                      `:stale-via` must be contained in the affect's sets, `:dependence` and
                      `:hop` must be equal.
     * `:not-named` — none of these vars is named.
     * `:frontier`  — each string occurs in some recall-frontier line.
     * `:passed-down` — `{kw #{writer}}` recorded on some changed var.
     * `:keywords`  — `{kw {…}}`: each keyword is perturbed, with these entries (`:delta`,
                      `:dependence`, `:producers` …) in the result's `:keywords`.
     * `:count`     — exactly this many couplings are named."
  [result {:keys [changed named not-named frontier passed-down keywords] n :count}]
  (let [a     (affects result)
        lines (get-in result [:run :recall-frontier])
        seen  (into #{} (map :sym) (:changes result))]
    (concat
     (when changed
       [{:ok?  (= (set changed) seen)
         :what (str "changed vars are " (pr-str (set changed))
                    (when (not= (set changed) seen) (str " - got " (pr-str seen))))}])
     (for [[sym want] named
           :let [got (a sym)]]
       (cond
         (nil? got) {:ok? false :what (str sym " is named - it is NOT")}
         :else
         (let [bad (cond-> []
                     (not (set/subset? (set (:via want)) (set (:via-keywords got))))
                     (conj (str "via " (pr-str (:via-keywords got))))
                     (not (set/subset? (set (:stale-via want)) (set (:stale-via got))))
                     (conj (str "stale-via " (pr-str (:stale-via got))))
                     (and (:dependence want) (not= (:dependence want) (:dependence got)))
                     (conj (str "dependence " (:dependence got)))
                     (and (:hop want) (not= (:hop want) (:hop got)))
                     (conj (str "hop " (:hop got))))]
           {:ok?  (empty? bad)
            :what (str sym " is named"
                       (when (seq (:via want)) (str " via " (pr-str (:via want))))
                       (when (seq (:stale-via want)) (str " stale-via " (pr-str (:stale-via want))))
                       (when (:dependence want) (str " by " (name (:dependence want))))
                       (when (:hop want) (str " at hop " (:hop want)))
                       (when (seq bad) (str " - got " (str/join ", " bad))))})))
     (for [sym not-named]
       {:ok? (not (contains? a sym)) :what (str sym " is not named")})
     (when n
       [{:ok? (= n (count a)) :what (str n " coupling(s) named" (when (not= n (count a)) (str " - got " (count a))))}])
     (for [[k want] keywords
           :let [got (get-in result [:keywords k])
                 ok? (and got (= want (select-keys got (keys want))))]]
       {:ok?  (boolean ok?)
        :what (str k " is perturbed " (pr-str want)
                   (when-not ok? (str " - got " (pr-str (some-> got (select-keys (keys want)))))))})
     (for [fragment frontier]
       {:ok?  (boolean (some #(str/includes? % fragment) lines))
        :what (str "the frontier says: " fragment)})
     (when passed-down
       (let [got (apply merge (map #(get-in % [:supply :passed-down]) (:changes result)))]
         [{:ok?  (= passed-down (select-keys got (keys passed-down)))
           :what (str "passed down: " (pr-str passed-down)
                      (when (not= passed-down (select-keys got (keys passed-down)))
                        (str " - got " (pr-str got))))}])))))

(defn run-scenario
  "Runs `scenario` in `repo`. Returns `{:scenario :result :checks :ok?}`."
  [repo scenario]
  (let [result (radius repo scenario)
        checks (vec (check result (:expect scenario)))]
    {:scenario scenario :result result :checks checks :ok? (every? :ok? checks)}))

;; ---------------------------------------------------------------------------
;; printing
;; ---------------------------------------------------------------------------

(defn- short-sym [sym] (str/replace (str sym) #"^tally\." ""))

(defn- wrap
  [text width indent]
  (let [lines (reduce (fn [lines word]
                        (let [cur (peek lines)]
                          (if (and (seq cur) (> (+ (count cur) 1 (count word)) width))
                            (conj lines word)
                            (conj (pop lines) (if (seq cur) (str cur " " word) word)))))
                      [""] (str/split (str/trim (str text)) #"\s+"))]
    (str/join (str "\n" indent) lines)))

(defn- counts
  [result]
  (let [a (vals (affects result))
        d (frequencies (map :dependence a))]
    (str (count a) " coupling(s) in " (count (:candidates result)) " file(s)"
         (when (seq (remove nil? (keys d)))
           (str ": " (get d :value 0) " by value, " (get d :effect 0) " by effect only")))))

(defn print-summary-line
  [{:keys [scenario result ok?]}]
  (println (format "%s %-28s %s%s"
                   (if ok? "ok  " "FAIL") (:name scenario) (counts result)
                   (if (:gap scenario) "   [known gap]" ""))))

(defn print-detail
  [{:keys [scenario result checks]}]
  (let [{:keys [name about edits opts gap]} scenario]
    (println)
    (println (str "== " name " " (str/join (repeat (max 3 (- 74 (count name))) "="))))
    (println (wrap about 78 ""))
    (println)
    (doseq [[file old new] edits]
      (println " edit" file)
      (doseq [l (str/split-lines old)] (println "   -" (str/trim l)))
      (doseq [l (str/split-lines new)] (println "   +" (str/trim l))))
    (when (seq opts) (println " with" (pr-str opts)))
    (println)
    (doseq [{:keys [sym status write-coupled? supply]} (:changes result)]
      (println " changed" (short-sym sym) (str "(" (clojure.core/name status)
                                               (when write-coupled? ", on the supply side") ")"))
      (doseq [[kind ks] supply]
        (println "         " (clojure.core/name kind)
                 (pr-str (if (map? ks) (into (sorted-map) ks) (into (sorted-set) ks))))))
    (println " named  " (counts result))
    (doseq [{:keys [target-sym hop via-keywords stale-via dependence]}
            (sort-by (juxt :hop #(if (= :effect (:dependence %)) 1 0) (comp str :target-sym))
                     (vals (affects result)))]
      (println (format "   hop %s  %-7s %-46s %s"
                       hop
                       (if dependence (clojure.core/name dependence) "")
                       (short-sym target-sym)
                       (str/join "  "
                                 (remove nil?
                                         [(when (seq via-keywords)
                                            (str "via " (str/join " " (sort via-keywords))))
                                          (when (seq stale-via)
                                            (str "calls " (str/join " " (map short-sym (sort-by str stale-via)))))])))))
    (println)
    (doseq [{:keys [ok? what]} checks]
      (println (if ok? "   ok  " "   FAIL") what))
    (when gap
      (println)
      (println (str " KNOWN GAP: " (wrap gap 66 "            "))))))

(defn -main
  [& args]
  (let [all      (scenarios)
        by-name  (into {} (map (juxt :name identity)) all)
        flags    (set (filter #(str/starts-with? % "--") args))
        sandbox  (second (drop-while #(not= "--sandbox" %) args))
        names    (remove #(or (str/starts-with? % "--") (= sandbox %)) args)
        unknown  (remove by-name names)]
    (cond
      (flags "--list")
      (doseq [{:keys [name about]} all]
        (println (format "%-28s %s" name (first (str/split (str about) #"(?<=\.)\s")))))

      (seq unknown)
      (do (println "unknown scenario(s):" (str/join ", " unknown) "(see --list)") (System/exit 2))

      :else
      (let [repo    (if sandbox (sandbox! sandbox) (sandbox!))
            chosen  (if (seq names) (map by-name names) all)
            results (mapv #(run-scenario repo %) chosen)]
        (if (seq names)
          (run! print-detail results)
          (do (run! print-summary-line results)
              (println)
              (println "Run `clojure -M:demo <name>` for the full radius of one scenario.")))
        (when-let [failed (seq (remove :ok? results))]
          (when-not (seq names) (run! print-detail failed)))
        (when sandbox
          (sh! repo "git" "checkout" "-q" "main")
          (println)
          (println "Sandbox repository:" repo)
          (println "  one branch per scenario; results under .blast-radius/<scenario>.edn")
          (println "  try your own edit there, commit it, and run:  blast-radius base..HEAD"))
        (shutdown-agents)
        (System/exit (if (every? :ok? results) 0 1))))))
