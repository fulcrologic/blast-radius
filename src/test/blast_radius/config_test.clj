(ns blast-radius.config-test
  "Unit tests for the project-configurable pieces that used to be hard-coded."
  (:require
   [blast-radius.analysis :as analysis]
   [blast-radius.dictionary :as dict]
   [clojure.test :refer [deftest is testing]]))

(deftest ownership-keywords-are-configurable
  (testing "the built-in default"
    (is (= :ownership (dict/auto-class :company/id #{})))
    (is (= :identity (dict/auto-class :tenant/id #{}))))
  (testing "a project's own tenant identity"
    (is (= :ownership (dict/auto-class :tenant/id #{} #{:tenant/id})))
    (is (= :identity (dict/auto-class :company/id #{} #{:tenant/id})))
    (is (= :ownership (dict/auto-class :invoice/tenant #{:invoice/tenant} #{:tenant/id}))
        "a RAD attribute named after the tenant entity")
    (is (= :specific (dict/auto-class :invoice/tenant #{} #{:tenant/id}))))
  (testing "build-dictionary threads the option and reads no implicit file"
    (let [d (dict/build-dictionary nil {:kw->files {:tenant/id #{"a.clj"}} :kw->vars {}}
                                   {:ownership-keywords #{:tenant/id}})]
      (is (= :ownership (get-in d [:keywords :tenant/id :class]))))))

(deftest sink-namespace-aliases-are-configurable
  (let [raw {:var-usages [{:from 'app.core :from-var 'save! :to 'app.db :name 'transact}
                          {:from 'app.core :from-var 'save! :to 'dataico.lib.datomic.api :name 'q}]}
        to  (fn [opts] (mapv :to (:call-usages (analysis/normalize raw opts))))]
    (is (= '[app.db/transact datomic.api/q] (to {})) "built-in aliases still apply")
    (is (= '[datomic.api/transact datomic.api/q] (to {:sink-ns-aliases '{app.db datomic.api}})))
    (is (= 'app.db (:to-ns (first (:call-usages (analysis/normalize raw {:sink-ns-aliases '{app.db datomic.api}})))))
        "the original namespace is kept for call-graph scoping")))
