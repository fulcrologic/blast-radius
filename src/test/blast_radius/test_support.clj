(ns blast-radius.test-support
  "Shared helpers for end-to-end tests: materialize a fixture app as a throwaway git repo,
   commit one edit, run the real pipeline (`cli/run`, native `clj-kondo`) and read the result."
  (:require
   [blast-radius.cli :as cli]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str])
  (:import
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(def ^:dynamic *repo* "The fixture repo directory of the running test namespace." nil)

(defn sh!
  "Runs `args` in `dir`, throwing with stderr on a non-zero exit."
  [dir & args]
  (let [{:keys [exit out err]} (apply shell/sh (concat args [:dir (str dir)]))]
    (when-not (zero? exit)
      (throw (ex-info (str "command failed: " (str/join " " args)) {:exit exit :err err})))
    out))

(defn fixture-repo
  "Returns a `use-fixtures :once` fn that copies classpath resource directory `resource` into a
   temp git repo (tagged `base`) configured with `config` (`.blast-radius.edn`), and binds
   `*repo*` to it."
  [resource config]
  (fn [f]
    (let [dir  (str (Files/createTempDirectory "blast-radius-fixture" (make-array FileAttribute 0)))
          from (io/file (io/resource resource))]
      (doseq [file (file-seq from) :when (.isFile file)]
        (let [target (io/file dir (str (.relativize (.toPath from) (.toPath file))))]
          (io/make-parents target)
          (io/copy file target)))
      (spit (io/file dir ".blast-radius.edn") (pr-str config))
      (sh! dir "git" "init" "-q" "-b" "main" ".")
      (sh! dir "git" "config" "user.email" "test@example.com")
      (sh! dir "git" "config" "user.name" "test")
      (sh! dir "git" "add" "-A")
      (sh! dir "git" "commit" "-q" "-m" "base")
      (sh! dir "git" "tag" "base")
      (binding [*repo* dir]
        (f)))))

(defn commit!
  "Commits `edits` (`[[repo-relative-file old-text new-text] …]`) on a fresh branch `label` off
   `base`."
  [label edits]
  (sh! *repo* "git" "checkout" "-q" "-B" label "base")
  (doseq [[file old new] edits]
    (let [f   (io/file *repo* file)
          src (slurp f)]
      (assert (str/includes? src old) (str "fixture edit does not apply: " old))
      (spit f (str/replace src old new))))
  (sh! *repo* "git" "commit" "-q" "-am" label))

(defn radius
  "Commits `edits` on branch `label`, runs the pipeline for `base..label` with `opts`, and
   returns the parsed `blast-radius.edn`."
  [label edits & [opts]]
  (commit! label edits)
  (let [out (str (io/file *repo* ".blast-radius" (str label ".edn")))]
    (io/make-parents out)
    (with-out-str
      (cli/run (merge {:repo-root *repo* :ref-a "base" :ref-b label :out-file out} opts)))
    (edn/read-string (slurp out))))

(defn named
  "Returns `{target-sym via-keywords}` for every coupling `result` named."
  [result]
  (into {} (for [c (:candidates result), a (:affects c)] [(:target-sym a) (:via-keywords a)])))

(defn affects
  "Returns `{target-sym affect}` for every coupling `result` named."
  [result]
  (into {} (for [c (:candidates result), a (:affects c)] [(:target-sym a) a])))

(defn changed-syms
  "Returns the set of changed var symbols `result` was seeded with."
  [result]
  (into #{} (map :sym) (:changes result)))
