(ns blast-radius.cli-test
  "Unit tests for the call-edge boundary facts `blast-radius.cli` derives from clj-kondo usages."
  (:require
   [blast-radius.cli :as cli]
   [clojure.test :refer [deftest is testing]]))

(defn- usage
  "A clj-kondo call usage of `callee` (`ns/name`) from var `caller` (`ns/name`)."
  [caller callee & {:as more}]
  (merge {:from (symbol (namespace caller)) :from-var (symbol (name caller))
          :to-ns (symbol (namespace callee)) :callee (symbol (name callee))
          :filename "src/app/ui.cljs" :row 1 :col 1}
         more))

(def ^:private vars
  [{:sym 'app.ui/Screen :defined-by 'com.fulcrologic.fulcro.components/defsc}
   {:sym 'app.m/save :defined-by 'com.fulcrologic.fulcro.mutations/defmutation}
   {:sym 'app.ui/helper :defined-by 'cljs.core/defn}])

(defn- facts [usages]
  (cli/edge-facts {:vars vars :call-usages usages} ["app."] nil cli/default-boundaries))

(deftest component-references-cross-the-reference-boundary
  (testing "a component named without being invoked is a reference"
    (let [f (facts [(usage 'app.ui/nav! 'app.ui/Screen :row 5 :col 20)])]
      (is (= :reference (get-in f [:boundary ['app.ui/nav! 'app.ui/Screen]])))
      (is (= #{} (get-in f [:edge-langs ['app.ui/nav! 'app.ui/Screen]])))))
  (testing "inside a composition call it is composed, a real edge"
    (let [f (facts [(usage 'app.ui/Parent 'com.fulcrologic.fulcro.components/get-query
                           :name 'get-query :arity 1 :row 5 :col 10 :end-row 5 :end-col 40)
                    (usage 'app.ui/Parent 'app.ui/Screen :row 5 :col 25)])]
      (is (nil? (get-in f [:boundary ['app.ui/Parent 'app.ui/Screen]])))
      (is (= #{:cljs} (get-in f [:edge-langs ['app.ui/Parent 'app.ui/Screen]]))))))

(deftest a-browser-mutation-call-is-a-message
  (let [f (facts [(usage 'app.ui/click! 'app.m/save :arity 1 :lang :cljs :filename "src/app/ui.cljc")
                  (usage 'app.ui/click! 'app.ui/helper :arity 0)])]
    (is (= :message (get-in f [:boundary ['app.ui/click! 'app.m/save]])))
    (is (nil? (get-in f [:boundary ['app.ui/click! 'app.ui/helper]])) "an ordinary call is not")))

(deftest dispatch-is-a-boundary-only-for-real-polymorphism
  (let [edges [{:from 'app.p/save! :to 'app/Cache :kind :protocol}
               {:from 'app.p/send! :to 'app/Email :kind :protocol}
               {:from 'app.p/send! :to 'app/Sms :kind :protocol}
               {:from 'app.bus/emit! :to 'app.h/on-paid :kind :registered}]]
    (is (= #{['app.p/send! 'app/Email] ['app.p/send! 'app/Sms]}
           (cli/dispatch-pairs edges (constantly true)))
        "one implementation is an indirect call; a declared registry stays a call")))

(deftest flag-coercion-is-shared-by-run-and-evaluate
  (is (= {:effect-only :skip :pass-down-depth 2 :slicing false :hub-threshold 40
          :plumbing-keywords #{:a/b :c/d} :boundaries #{}}
         (cli/coerce-boundary-flags {:effect-only "skip" :pass-down-depth "2" :slicing "false"
                                     :hub-threshold "40" :plumbing-keywords ":a/b,:c/d"
                                     :boundaries "none"}))
      "evaluate reads these flags as strings too: an uncoerced \"skip\" silently means :name"))
