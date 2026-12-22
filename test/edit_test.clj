(ns edit-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.edn]
            [clojure.string]
            [edit]
            [graph]))

(def nodes-file
  "{:nodes {:web {:name \"Web\" ;; keep me\n               :type \"frontend\"}\n         :api nil}\n :edges {[:web :api] {:direction :->}}}")

(def small-file "{:nodes {:a nil}\n :edges {}\n :boxes {:grp {:components #{:a}}}}")

(def no-boxes-file "{:nodes {:a nil}\n :edges {}}")

(def nil-box-file "{:nodes {:a nil}\n :edges {}\n :boxes {:empty nil}}")

(def vec-box-file "{:nodes {:a nil :b nil}\n :edges {}\n :boxes {:zone {:components [:a]}}}")

(def tri-file "{:nodes {:a nil :b nil :c nil}\n :edges {[:a :b] {:direction :-> :name \"x\"}}}")

(deftest set-attr-replaces-value-preserving-comment
  (is (= "{:nodes {:web {:name \"Web UI\" ;; keep me\n               :type \"frontend\"}\n         :api nil}\n :edges {[:web :api] {:direction :->}}}"
         (edit/set-attr nodes-file {:section :nodes :id "web" :attr :name
                                    :value "\"Web UI\"" :fallback false}))))

(deftest set-attr-appends-missing-attr
  (is (= "{:nodes {:web {:name \"Web\" ;; keep me\n               :type \"frontend\" :lang \"clojure\"}\n         :api nil}\n :edges {[:web :api] {:direction :->}}}"
         (edit/set-attr nodes-file {:section :nodes :id "web" :attr :lang
                                    :value "\"clojure\"" :fallback false}))))

(deftest set-attr-on-nil-value-creates-map
  (is (= "{:nodes {:web {:name \"Web\" ;; keep me\n               :type \"frontend\"}\n         :api {:type \"svc\"}}\n :edges {[:web :api] {:direction :->}}}"
         (edit/set-attr nodes-file {:section :nodes :id "api" :attr :type
                                    :value "\"svc\"" :fallback false}))))

(deftest set-attr-fallback-rules
  ;; :fallback true: bare word -> string; :fallback false: bad EDN -> error
  (is (clojure.string/includes?
       (edit/set-attr nodes-file {:section :nodes :id "web" :attr :owner
                                  :value "platform team" :fallback true})
       ":owner \"platform team\""))
  (is (thrown-with-msg? Exception #"does not parse as EDN"
        (edit/set-attr nodes-file {:section :nodes :id "web" :attr :owner
                                   :value "{:unclosed" :fallback false}))))

(deftest edits-refuse-content-after-the-root-map
  ;; the page shows such a file as an error (#92), so edits must not land in it
  (is (thrown-with-msg? Exception #"content after the end of the graph"
        (edit/set-attr "{:nodes {:a {}}}\n :edges {}" {:section :nodes :id "a" :attr :owner
                                                      :value "x" :fallback true})))
  (is (clojure.string/includes?
       (edit/set-attr "{:nodes {:a {}}}\n; note\n#_ {:b {}}\n" {:section :nodes :id "a" :attr :owner
                                                                :value "x" :fallback true})
       ":owner \"x\"")))

(deftest set-attr-on-edge-by-endpoint-pair
  (is (= "{:nodes {:web {:name \"Web\" ;; keep me\n               :type \"frontend\"}\n         :api nil}\n :edges {[:web :api] {:direction :-> :name \"REST\"}}}"
         (edit/set-attr nodes-file {:section :edges :id ["web" "api"] :attr :name
                                    :value "\"REST\"" :fallback false}))))

(deftest del-attr-removes-pair
  (is (= "{:nodes {:web {:name \"Web\" ;; keep me\n}\n         :api nil}\n :edges {[:web :api] {:direction :->}}}"
         (edit/del-attr nodes-file {:section :nodes :id "web" :attr :type}))))

(deftest unknown-targets-fail-with-named-errors
  (is (thrown-with-msg? Exception #"unknown node \"ghost\""
        (edit/set-attr nodes-file {:section :nodes :id "ghost" :attr :a :value "1" :fallback false})))
  (is (thrown-with-msg? Exception #"unknown edge \[a b\]"
        (edit/set-attr nodes-file {:section :edges :id ["a" "b"] :attr :a :value "1" :fallback false}))))

(deftest vector-form-refused
  (is (thrown-with-msg? Exception #"pre-v2 vector form"
        (edit/set-attr "{:nodes {:a nil} :edges [{:nodes [:a :a]}]}"
                       {:section :edges :id ["a" "a"] :attr :x :value "1" :fallback false}))))

;; add-edge/retarget-edge consult edge-pairs (a (keys ..) walk) before the
;; usual sect-val vector-form guard runs; box-add/add-box consult exists?
;; on :boxes the same way. Both must refuse cleanly instead of leaking a
;; raw ClassCastException from (keys <vector>).
(def vec-edges-file "{:nodes {:a nil :b nil}\n :edges [{:nodes [:a :b]}]}")
(def vec-boxes-file "{:nodes {:a nil}\n :boxes [{:name \"g\" :components #{:a}}]}")

(deftest add-edge-refuses-vector-form-edges-before-walking-keys
  (let [e (try (edit/add-edge vec-edges-file {:from "a" :to "b" :direction nil})
               (catch Exception e e))]
    (is (some? e))
    (is (true? (:edit-error (ex-data e))))
    (is (= "pre-v2 vector form: convert edges to map form to edit" (.getMessage e)))))

(deftest retarget-edge-refuses-vector-form-edges-before-walking-keys
  (let [e (try (edit/retarget-edge vec-edges-file {:edge ["a" "b"] :end "target" :to "b"})
               (catch Exception e e))]
    (is (some? e))
    (is (true? (:edit-error (ex-data e))))
    (is (= "pre-v2 vector form: convert edges to map form to edit" (.getMessage e)))))

(deftest add-box-refuses-vector-form-boxes-before-walking-keys
  (let [e (try (edit/add-box vec-boxes-file {:id "h"})
               (catch Exception e e))]
    (is (some? e))
    (is (true? (:edit-error (ex-data e))))
    (is (= "pre-v2 vector form: convert boxes to map form to edit" (.getMessage e)))))

(deftest box-add-refuses-vector-form-boxes-before-walking-keys
  ;; member "ghost" isn't a node, so the :nodes exists? check short-circuits
  ;; false and falls through to the :boxes branch, hitting the same guard.
  (let [e (try (edit/box-add vec-boxes-file {:box "g" :member "ghost"})
               (catch Exception e e))]
    (is (some? e))
    (is (true? (:edit-error (ex-data e))))
    (is (= "pre-v2 vector form: convert boxes to map form to edit" (.getMessage e)))))

(deftest add-node-appends-entry
  (let [out (edit/add-node small-file {:id "b" :attrs-text nil})]
    (is (clojure.string/includes? out ":b nil"))
    ;; still parses and normalizes clean
    (is (contains? (:nodes (graph/normalize (clojure.edn/read-string out))) "b"))))

(deftest add-node-duplicate-fails
  (is (thrown-with-msg? Exception #"node \"a\" already exists"
        (edit/add-node small-file {:id "a" :attrs-text nil}))))

(deftest add-edge-appends-with-direction
  (let [out (-> small-file
                (edit/add-node {:id "b" :attrs-text nil})
                (edit/add-edge {:from "a" :to "b" :direction "->"}))]
    (is (clojure.string/includes? out "[:a :b] {:direction :->}"))))

(deftest add-edge-requires-known-endpoints-and-no-duplicate
  (is (thrown-with-msg? Exception #"unknown node or box \"ghost\""
        (edit/add-edge small-file {:from "a" :to "ghost" :direction nil})))
  (let [out (-> small-file (edit/add-node {:id "b" :attrs-text nil})
                (edit/add-edge {:from "a" :to "b" :direction nil}))]
    (is (thrown-with-msg? Exception #"edge \[a b\] already exists"
          (edit/add-edge out {:from "b" :to "a" :direction nil})))))

(deftest add-box-and-box-add
  (let [out (-> small-file
                (edit/add-box {:id "zone"})
                (edit/box-add {:box "zone" :member "a"}))]
    (is (clojure.string/includes? out ":zone {:components [:a]}"))
    (is (thrown-with-msg? Exception #"box \"grp\" already exists"
          (edit/add-box out {:id "grp"})))))

(deftest box-add-appends-to-existing-set
  (let [out (-> small-file (edit/add-node {:id "b" :attrs-text nil})
                (edit/box-add {:box "grp" :member "b"}))]
    (is (contains? (set (:components (first (:boxes (graph/normalize (clojure.edn/read-string out))))))
                   "n:b"))))

(deftest add-node-on-malformed-edn-fails-wrapped
  (let [e (try (edit/add-node "{:nodes {:a" {:id "b" :attrs-text nil})
               (catch Exception e e))]
    (is (some? e))
    (is (true? (:edit-error (ex-data e))))
    (is (re-find #"does not parse as EDN" (.getMessage e)))))

(deftest add-box-creates-missing-boxes-section
  (let [out (edit/add-box no-boxes-file {:id "zone"})]
    (is (clojure.string/includes? out ":boxes {:zone {:components []}}"))
    (is (some #(= (:name %) "zone")
              (:boxes (graph/normalize (clojure.edn/read-string out)))))))

(deftest box-add-unknown-member-fails
  (is (thrown-with-msg? Exception #"unknown node or box \"ghost\""
        (edit/box-add small-file {:box "grp" :member "ghost"}))))

(defn- memberships
  "box name -> set of member ids, from the normalized file text."
  [text]
  (let [g (graph/normalize (clojure.edn/read-string text))]
    {:boxes (into {} (map (fn [b] [(:name b) (set (:components b))])) (:boxes g))
     :warnings (:warnings g)}))

(deftest box-add-moves-a-member-out-of-its-current-box
  ;; adding a node that sits in another box moved nothing: it ended up in
  ;; both, and the loader kept it in the first (#112)
  (let [out (edit/box-add "{:nodes {:a {} :b {}} :boxes {:left {:components #{:a}} :right {:components #{:b}}}}"
                          {:box "right" :member "a"})
        {:keys [boxes warnings]} (memberships out)]
    (is (= #{} (get boxes "left")))
    (is (= #{"n:a" "n:b"} (get boxes "right")))
    (is (= [] warnings))))

(deftest box-add-moves-a-nested-box
  (let [out (edit/box-add (str "{:nodes {:a {}} :boxes {:outer {:components #{:inner}}"
                               " :inner {:components #{:a}} :other {:components #{}}}}")
                          {:box "other" :member "inner"})
        {:keys [boxes warnings]} (memberships out)]
    (is (= #{} (get boxes "outer")))
    (is (= #{"b:inner"} (get boxes "other")))
    (is (= [] warnings))))

(deftest moving-into-or-out-of-a-box-drops-the-cell
  ;; a :pos counts from the box an element is in: moved to another, its
  ;; cell would mean somewhere else
  (let [f "{:nodes {:a {:pos [3 4]} :b {:pos [1 1]}}\n :boxes {:x {:pos [0 0] :components #{:b}}\n         :y {:pos [9 0] :components #{}}}}"
        into-y (edit/box-add f {:box "y" :member "a"})
        out-of-x (edit/box-remove f {:box "x" :member "b"})
        x-to-y (edit/box-add f {:box "y" :member "b"})]
    (is (nil? (get-in (clojure.edn/read-string into-y) [:nodes :a :pos])))
    (is (nil? (get-in (clojure.edn/read-string out-of-x) [:nodes :b :pos])))
    (is (nil? (get-in (clojure.edn/read-string x-to-y) [:nodes :b :pos])))
    (is (= [9 0] (get-in (clojure.edn/read-string into-y) [:boxes :y :pos])) "the box keeps its own")))

(deftest wrap-hands-the-cell-to-the-new-box
  (let [out (edit/wrap "{:nodes {:a {:pos [3 4] :name \"A\"}}}" {:box "w" :member "a"})
        data (clojure.edn/read-string out)]
    (is (= [3 4] (get-in data [:boxes :w :pos])))
    (is (= [0 0] (get-in data [:nodes :a :pos])) "on the new box's first cell")
    (is (= "A" (get-in data [:nodes :a :name])))))

(deftest wrapping-an-arranged-box-keeps-its-contents-placed
  (let [f "{:nodes {:a {:pos [1 2]}}\n :boxes {:x {:pos [5 5] :components #{:a}}}}"
        g (graph/normalize (clojure.edn/read-string (edit/wrap f {:box "w" :member "x"})))]
    (is (empty? (:warnings g)))
    (is (= [1 2] (get-in g [:nodes "a" :pos])))))

(deftest box-add-refuses-a-box-inside-its-own-content
  (let [t "{:nodes {:a {}} :boxes {:outer {:components #{:mid}} :mid {:components #{:inner}} :inner {:components #{:a}}}}"]
    (is (thrown-with-msg? Exception #"a box can't go inside its own content"
          (edit/box-add t {:box "inner" :member "outer"})))
    (is (thrown-with-msg? Exception #"a box can't go inside its own content"
          (edit/box-add t {:box "mid" :member "outer"})))))

(deftest box-add-self-containment-fails
  (is (thrown-with-msg? Exception #"a box cannot contain itself"
        (edit/box-add small-file {:box "grp" :member "grp"}))))

(deftest box-add-duplicate-member-set-form-fails
  ;; grp's :components is set-form #{:a}; "a" is already a member
  (is (thrown-with-msg? Exception #"\"a\" is already in box \"grp\""
        (edit/box-add small-file {:box "grp" :member "a"})))
  ;; the failed attempt didn't mutate/consume small-file — a fresh,
  ;; genuinely new box-add against the same original text still
  ;; succeeds cleanly, proving there's no corruption path
  (let [out (-> small-file (edit/add-node {:id "b" :attrs-text nil})
                (edit/box-add {:box "grp" :member "b"}))]
    (is (contains? (set (:components (first (:boxes (graph/normalize (clojure.edn/read-string out))))))
                   "n:b"))))

(deftest box-add-duplicate-member-vector-form-fails
  ;; zone's :components is vector-form [:a]; "a" is already a member
  (is (thrown-with-msg? Exception #"\"a\" is already in box \"zone\""
        (edit/box-add vec-box-file {:box "zone" :member "a"})))
  (let [out (edit/box-add vec-box-file {:box "zone" :member "b"})]
    (is (contains? (set (:components (first (:boxes (graph/normalize (clojure.edn/read-string out))))))
                   "n:b"))))

(deftest box-add-materializes-nil-box-entry
  (let [out (edit/box-add nil-box-file {:box "empty" :member "a"})]
    (is (clojure.string/includes? out ":empty {:components [:a]}"))
    (is (contains? (set (:components (first (filter #(= (:name %) "empty")
                                                      (:boxes (graph/normalize (clojure.edn/read-string out)))))))
                   "n:a"))))

(deftest retarget-edge-rewrites-key-only
  (is (= "{:nodes {:a nil :b nil :c nil}\n :edges {[:a :c] {:direction :-> :name \"x\"}}}"
         (edit/retarget-edge tri-file {:edge ["a" "b"] :end "target" :to "c"}))))

(deftest retarget-edge-frees-the-moved-end-it-put-on-a-side
  (let [f "{:nodes {:a nil :b nil :c nil}\n :edges {[:a :b] {:ends [[:right 10] [:left 20]]}}}"]
    (is (= "{:nodes {:a nil :b nil :c nil}\n :edges {[:a :c] {:ends [[:right 10] nil]}}}"
           (edit/retarget-edge f {:edge ["a" "b"] :end "target" :to "c"})))
    (is (= "{:nodes {:a nil :b nil :c nil}\n :edges {[:c :b] {:ends [nil [:left 20]]}}}"
           (edit/retarget-edge f {:edge ["a" "b"] :end "source" :to "c"}))))
  ;; a stray key that is no pair doesn't get in the way
  (is (= "{:nodes {:a nil :b nil :c nil}\n :edges {:junk 1 [:a :c] {:ends [[:right 10] nil]}}}"
         (edit/retarget-edge "{:nodes {:a nil :b nil :c nil}\n :edges {:junk 1 [:a :b] {:ends [[:right 10] [:left 20]]}}}"
                             {:edge ["a" "b"] :end "target" :to "c"})))
  ;; the only end put on a side goes, :ends with it
  (is (= "{:nodes {:a nil :b nil :c nil}\n :edges {[:a :c] {:name \"x\"}}}"
         (edit/retarget-edge "{:nodes {:a nil :b nil :c nil}\n :edges {[:a :b] {:name \"x\" :ends [nil [:left 20]]}}}"
                             {:edge ["a" "b"] :end "target" :to "c"}))))

(deftest retarget-edge-validates
  (is (thrown-with-msg? Exception #"unknown node or box \"ghost\""
        (edit/retarget-edge tri-file {:edge ["a" "b"] :end "source" :to "ghost"})))
  (let [two (edit/add-edge tri-file {:from "a" :to "c" :direction nil})]
    (is (thrown-with-msg? Exception #"edge \[a c\] already exists"
          (edit/retarget-edge two {:edge ["a" "b"] :end "target" :to "c"}))))
  (is (thrown-with-msg? Exception #"cannot connect an element to itself"
        (edit/retarget-edge tri-file {:edge ["a" "b"] :end "target" :to "a"}))))

(deftest set-direction-sets-attr-never-swaps-key
  (is (= "{:nodes {:a nil :b nil :c nil}\n :edges {[:a :b] {:direction :<- :name \"x\"}}}"
         (edit/set-direction tri-file {:edge ["a" "b"] :direction "<-"})))
  ;; edge with nil value gets a map
  (let [f "{:nodes {:a nil :b nil}\n :edges {[:a :b] nil}}"]
    (is (= "{:nodes {:a nil :b nil}\n :edges {[:a :b] {:direction :<->}}}"
           (edit/set-direction f {:edge ["a" "b"] :direction "<->"})))))

(def casc-file
  (str "{:nodes {:a nil :b nil :c nil}\n"
       " :edges {[:a :b] {:direction :->}\n"
       "         [:c :grp] nil}\n"
       " :boxes {:grp {:components #{:a :inner}}\n"
       "         :inner {:components [:b]}}}"))

(deftest delete-edge-removes-only-that-entry
  (let [out (edit/delete casc-file {:section :edges :id ["a" "b"]})]
    (is (not (clojure.string/includes? out "[:a :b]")))
    (is (clojure.string/includes? out "[:c :grp]"))))

(deftest delete-node-cascades-edges-and-memberships
  (let [out (edit/delete casc-file {:section :nodes :id "a"})
        g (graph/normalize (clojure.edn/read-string out))]
    (is (not (contains? (:nodes g) "a")))
    (is (empty? (filter (fn [e] (= "a" (:source e))) (:edges g))))
    (is (= [] (:warnings g)))))     ; no dangling references left behind

(deftest delete-box-releases-members-and-references
  (let [out (edit/delete casc-file {:section :boxes :id "grp"})
        g (graph/normalize (clojure.edn/read-string out))]
    (is (nil? (some (fn [b] (when (= "grp" (:name b)) b)) (:boxes g))))
    ;; inner survives, unboxed; c's edge to grp is gone; a-b (unrelated to
    ;; grp) is untouched
    (is (some (fn [b] (= "inner" (:name b))) (:boxes g)))
    (is (empty? (filter (fn [e] (or (= "grp" (:source e)) (= "grp" (:target e))))
                        (:edges g))))
    (is (some (fn [e] (and (= "a" (:source e)) (= "b" (:target e)))) (:edges g)))
    (is (= [] (:warnings g)))))

(deftest apply-ops-batch-is-atomic
  (let [ops [{:op "add-node" :id "x"}
             {:op "add-edge" :from "x" :to "ghost"}]]   ; second op fails
    (is (= {:error "unknown node or box \"ghost\""}
           (edit/apply-ops small-file ops))))
  (let [{:keys [text]} (edit/apply-ops small-file
                                       [{:op "add-node" :id "x"}
                                        {:op "add-edge" :from "a" :to "x" :direction "->"}])]
    (is (clojure.string/includes? text "[:a :x] {:direction :->}"))))

(deftest split-edge-batch-keeps-attrs-on-the-first-half
  ;; the batch creation-ops builds for n n e on [:a :b] (tri-file: :-> named "x")
  (let [{:keys [text error]} (edit/apply-ops tri-file
                                             [{:op "add-node" :id "m"}
                                              {:op "retarget-edge" :edge ["a" "b"] :end "target" :to "m"}
                                              {:op "add-edge" :from "m" :to "b" :direction "->"}])
        edges (:edges (clojure.edn/read-string text))]
    (is (nil? error))
    (is (= {:direction :-> :name "x"} (get edges [:a :m])))
    (is (= {:direction :->} (get edges [:m :b])))
    (is (not (contains? edges [:a :b]))))
  (let [{:keys [text error]} (edit/apply-ops "{:nodes {:a nil :b nil}\n :edges {[:a :b] nil}}"
                                             [{:op "add-node" :id "m"}
                                              {:op "retarget-edge" :edge ["a" "b"] :end "target" :to "m"}
                                              {:op "add-edge" :from "m" :to "b"}])
        edges (:edges (clojure.edn/read-string text))]
    (is (nil? error))
    (is (contains? edges [:a :m]))
    (is (nil? (get edges [:m :b])))))

(deftest apply-ops-normalizes-string-payloads
  (let [{:keys [text]} (edit/apply-ops small-file
                                       [{:op "set-attr" :section "nodes" :id "a"
                                         :attr "type" :value "\"svc\"" :fallback false}])]
    (is (clojure.string/includes? text ":type \"svc\""))))

(deftest apply-ops-rejects-invalid-attr-name
  ;; norm-op keywordizes the browser's raw attr string and set-attr/del-attr
  ;; write it straight into the file; an unvalidated name containing a
  ;; space (or other non-ident char) would corrupt the EDN on write.
  (is (= {:error "invalid attribute name \"my key\""}
         (edit/apply-ops small-file [{:op "set-attr" :section "nodes" :id "a"
                                       :attr "my key" :value "1" :fallback false}])))
  (is (= {:error "invalid attribute name \"my key\""}
         (edit/apply-ops small-file [{:op "del-attr" :section "nodes" :id "a"
                                       :attr "my key"}])))
  (is (= {:error "invalid attribute name \"   \""}
         (edit/apply-ops small-file [{:op "set-attr" :section "nodes" :id "a"
                                       :attr "   " :value "1" :fallback false}])))
  (let [{:keys [text]} (edit/apply-ops small-file
                                       [{:op "set-attr" :section "nodes" :id "a"
                                         :attr "lang" :value "\"clojure\"" :fallback false}])]
    (is (clojure.string/includes? text ":lang \"clojure\""))))

(deftest apply-ops-unknown-op
  (is (= {:error "unknown op \"frobnicate\""}
         (edit/apply-ops small-file [{:op "frobnicate"}]))))

(deftest apply-ops-unknown-section-fails-cleanly
  ;; ledger finding from Task 1: `unknown!` throws a raw
  ;; IllegalArgumentException for a section outside :nodes/:edges/:boxes.
  ;; apply-ops must catch this at dispatch time, not let it escape raw.
  (is (= {:error "unknown section \"bogus\""}
         (edit/apply-ops small-file [{:op "set-attr" :section "bogus" :id "a"
                                       :attr "x" :value "1" :fallback false}]))))

;; --- rename -----------------------------------------------------------

(def rename-file
  (str "{:nodes {:api {:name \"API\" ;; keep me\n"
       "               :type \"svc\"}\n"
       "         :db nil}\n"
       " :edges {[:api :db] {:direction :->}\n"
       "         [:db :zone] {:direction :-}}\n"
       " :boxes {:zone {:components #{:api :inner}}\n"
       "         :inner {:components [:db]}}}"))

(deftest rename-node-rewrites-key-and-every-reference
  (is (= (str "{:nodes {:gateway {:name \"API\" ;; keep me\n"
              "               :type \"svc\"}\n"
              "         :db nil}\n"
              " :edges {[:gateway :db] {:direction :->}\n"
              "         [:db :zone] {:direction :-}}\n"
              " :boxes {:zone {:components #{:gateway :inner}}\n"
              "         :inner {:components [:db]}}}")
         (edit/rename rename-file {:section :nodes :id "api" :to "gateway"}))))

(deftest rename-box-rewrites-key-edge-endpoints-and-membership
  (is (= (str "{:nodes {:api {:name \"API\" ;; keep me\n"
              "               :type \"svc\"}\n"
              "         :db nil}\n"
              " :edges {[:api :db] {:direction :->}\n"
              "         [:db :zone] {:direction :-}}\n"
              " :boxes {:zone {:components #{:api :core}}\n"
              "         :core {:components [:db]}}}")
         (edit/rename rename-file {:section :boxes :id "inner" :to "core"}))))

(deftest rename-to-non-keyword-id-writes-strings
  (let [out (edit/rename rename-file {:section :nodes :id "db" :to "my db"})]
    (is (clojure.string/includes? out "\"my db\" nil"))
    (is (clojure.string/includes? out "[:api \"my db\"]"))
    (is (clojure.string/includes? out "[\"my db\" :zone]"))
    (is (clojure.string/includes? out "{:components [\"my db\"]}"))))

(deftest rename-refusals
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown node"
                        (edit/rename rename-file {:section :nodes :id "nope" :to "x"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already exists"
                        (edit/rename rename-file {:section :nodes :id "api" :to "zone"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already exists"
                        (edit/rename rename-file {:section :boxes :id "inner" :to "db"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"empty"
                        (edit/rename rename-file {:section :nodes :id "api" :to "  "})))
  (is (= rename-file (edit/rename rename-file {:section :nodes :id "api" :to "api"}))))

(deftest apply-ops-dispatches-rename
  (let [{:keys [text error]} (edit/apply-ops rename-file
                                             [{:op "rename" :section "nodes" :id "api" :to "gw"}])]
    (is (nil? error))
    (is (clojure.string/includes? text "[:gw :db]"))))

(deftest rename-refuses-an-id-already-referenced-elsewhere
  ;; a dangling edge endpoint or membership naming the new id would turn
  ;; into a duplicate key and leave the file unparseable
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already"
                        (edit/rename "{:nodes {:api nil :db nil} :edges {[:api :db] nil [:gw :db] nil}}"
                                     {:section :nodes :id "api" :to "gw"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already"
                        (edit/rename "{:nodes {:api nil} :boxes {:z {:components #{:api :gw}}}}"
                                     {:section :nodes :id "api" :to "gw"}))))

(deftest rename-refuses-a-name-shared-by-a-node-and-a-box
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"both a node and a box"
                        (edit/rename "{:nodes {:x nil} :edges {} :boxes {:x {:components []}}}"
                                     {:section :boxes :id "x" :to "y"}))))

(deftest rename-refuses-multi-line-ids
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"single line"
                        (edit/rename rename-file {:section :nodes :id "api" :to "gate\nway"}))))

(deftest rename-skips-uneval-forms-inside-references
  (is (= "{:nodes {:gw nil :db nil} :edges {[:gw #_:x :db] nil}}"
         (edit/rename "{:nodes {:api nil :db nil} :edges {[:api #_:x :db] nil}}"
                      {:section :nodes :id "api" :to "gw"}))))

;; --- wrap -------------------------------------------------------------

(deftest wrap-top-level-node-creates-a-box-around-it
  (is (= "{:nodes {:a nil} :edges {} :boxes {:w {:components [:a]}}}"
         (edit/wrap "{:nodes {:a nil} :edges {} :boxes {}}" {:box "w" :member "a"}))))

(deftest wrap-nested-node-takes-its-place-in-the-parent
  (is (= "{:nodes {:a nil :b nil} :edges {} :boxes {:outer {:components #{:w :b}} :w {:components [:a]}}}"
         (edit/wrap "{:nodes {:a nil :b nil} :edges {} :boxes {:outer {:components #{:a :b}}}}"
                    {:box "w" :member "a"}))))

(deftest wrap-nested-box-keeps-vector-order
  (is (= "{:nodes {:a nil} :edges {} :boxes {:outer {:components [:x :w :y]} :inner {:components [:a]} :w {:components [:inner]}}}"
         (edit/wrap "{:nodes {:a nil} :edges {} :boxes {:outer {:components [:x :inner :y]} :inner {:components [:a]}}}"
                    {:box "w" :member "inner"}))))

(deftest wrap-refusals
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown node or box"
                        (edit/wrap "{:nodes {:a nil}}" {:box "w" :member "nope"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already exists"
                        (edit/wrap "{:nodes {:a nil} :boxes {:w nil}}" {:box "w" :member "a"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already exists"
                        (edit/wrap "{:nodes {:a nil :w nil}}" {:box "w" :member "a"}))))

(deftest apply-ops-dispatches-wrap
  (let [{:keys [text error]} (edit/apply-ops "{:nodes {:a nil} :boxes {}}"
                                             [{:op "wrap" :box "w" :member "a"}])]
    (is (nil? error))
    (is (clojure.string/includes? text ":w {:components [:a]}"))))

(deftest wrap-member-listed-in-two-boxes-ends-up-only-in-the-new-one
  (is (= "{:nodes {:a nil} :boxes {:p {:components [:w]} :q {:components []} :w {:components [:a]}}}"
         (edit/wrap "{:nodes {:a nil} :boxes {:p {:components [:a]} :q {:components [:a]}}}"
                    {:box "w" :member "a"}))))

(deftest wrap-skips-uneval-forms-in-components
  (is (= "{:nodes {:a nil :b nil} :boxes {:outer {:components [#_:x :w :b]} :w {:components [:a]}}}"
         (edit/wrap "{:nodes {:a nil :b nil} :boxes {:outer {:components [#_:x :a :b]}}}"
                    {:box "w" :member "a"}))))

(deftest wrap-refuses-a-box-id-already-referenced
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already referenced"
                        (edit/wrap "{:nodes {:a nil} :boxes {:outer {:components #{:a :w}}}}"
                                   {:box "w" :member "a"}))))

(deftest wrap-refuses-a-member-name-shared-by-a-node-and-a-box
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"both a node and a box"
                        (edit/wrap "{:nodes {:x nil} :boxes {:outer {:components [:x]} :x {:components []}}}"
                                   {:box "w" :member "x"}))))

;; --- box-remove -------------------------------------------------------

(deftest box-remove-from-top-level-box-frees-the-member
  (is (= "{:nodes {:a nil :b nil} :boxes {:g {:components #{:b}}}}"
         (edit/box-remove "{:nodes {:a nil :b nil} :boxes {:g {:components #{:a :b}}}}"
                          {:box "g" :member "a"}))))

(deftest box-remove-from-nested-box-moves-the-member-to-the-parent
  (is (= "{:nodes {:a nil} :boxes {:outer {:components [:inner :a]} :inner {:components []}}}"
         (edit/box-remove "{:nodes {:a nil} :boxes {:outer {:components [:inner]} :inner {:components [:a]}}}"
                          {:box "inner" :member "a"}))))

(deftest box-remove-refusals
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown box"
                        (edit/box-remove "{:nodes {:a nil} :boxes {}}" {:box "g" :member "a"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not in box"
                        (edit/box-remove "{:nodes {:a nil} :boxes {:g {:components []}}}"
                                         {:box "g" :member "a"}))))

(deftest apply-ops-dispatches-box-remove
  (let [{:keys [text error]} (edit/apply-ops "{:nodes {:a nil} :boxes {:g {:components [:a]}}}"
                                             [{:op "box-remove" :box "g" :member "a"}])]
    (is (nil? error))
    (is (= "{:nodes {:a nil} :boxes {:g {:components []}}}" text))))

(deftest name-edit-with-rename-lands-in-one-batch
  ;; the inspector posts set-attr name + rename together when a name edit
  ;; derives a new id; a collision must leave the name untouched as well
  (let [{:keys [text error]} (edit/apply-ops nodes-file
                                             [{:op "set-attr" :section "nodes" :id "web"
                                               :attr "name" :value "Web Server" :fallback true}
                                              {:op "rename" :section "nodes" :id "web" :to "web-server"}])]
    (is (nil? error))
    (is (clojure.string/includes? text ":web-server {:name \"Web Server\""))
    (is (clojure.string/includes? text "[:web-server :api]")))
  (is (= {:error "\"api\" already exists"}
         (edit/apply-ops nodes-file
                         [{:op "set-attr" :section "nodes" :id "web"
                           :attr "name" :value "Api" :fallback true}
                          {:op "rename" :section "nodes" :id "web" :to "api"}]))))

(deftest creation-batches-name-the-new-element
  ;; the toolbar prompts create node, box and edge together with a :name
  (let [{:keys [text error]} (edit/apply-ops small-file
                                             [{:op "add-node" :id "web-server"}
                                              {:op "set-attr" :section "nodes" :id "web-server"
                                               :attr "name" :value "\"Web Server\"" :fallback false}])]
    (is (nil? error))
    (is (clojure.string/includes? text ":web-server {:name \"Web Server\"}")))
  (let [{:keys [text error]} (edit/apply-ops small-file
                                             [{:op "wrap" :box "backend" :member "a"}
                                              {:op "set-attr" :section "boxes" :id "backend"
                                               :attr "name" :value "\"Backend\"" :fallback false}])]
    (is (nil? error))
    (is (clojure.string/includes? text ":backend {:components [:a] :name \"Backend\"}")))
  (let [{:keys [text error]} (edit/apply-ops tri-file
                                             [{:op "add-edge" :from "a" :to "c" :direction "->"}
                                              {:op "set-attr" :section "edges" :id ["a" "c"]
                                               :attr "name" :value "\"Calls\"" :fallback false}])]
    (is (nil? error))
    (is (clojure.string/includes? text "[:a :c] {:direction :-> :name \"Calls\"}"))))

(deftest edits-keep-a-theme-key
  (let [themed "{:theme {:base :nord :accent \"#b58900\"} ;; look\n :nodes {:a nil}\n :edges {}}"
        out (edit/add-node themed {:id "b" :attrs-text nil})
        data (clojure.edn/read-string out)]
    (is (clojure.string/includes? out "{:theme {:base :nord :accent \"#b58900\"} ;; look"))
    (is (= {:base :nord :accent "#b58900"} (:theme data)))
    (is (contains? (:nodes data) :b))))

(deftest set-theme-adds-a-theme-key
  (let [out (edit/set-theme small-file {:theme "nord"})]
    (is (clojure.string/ends-with? out "}}}\n :theme :nord}"))
    (is (= :nord (:theme (clojure.edn/read-string out))))
    (is (= {:a nil} (:nodes (clojure.edn/read-string out))))))

(deftest set-theme-replaces-a-named-theme-keeping-comments
  (is (= "{:theme :one-dark ;; look\n :nodes {:a nil}\n :edges {}}"
         (edit/set-theme "{:theme :dracula ;; look\n :nodes {:a nil}\n :edges {}}"
                         {:theme "one-dark"}))))

(deftest set-theme-without-a-name-removes-the-key
  (let [out (edit/set-theme "{:theme :nord\n :nodes {:a nil}}" {:theme nil})]
    (is (not (contains? (clojure.edn/read-string out) :theme)))
    (is (= {:a nil} (:nodes (clojure.edn/read-string out)))))
  (is (= small-file (edit/set-theme small-file {:theme nil}))))

(deftest set-theme-refuses-to-overwrite-a-custom-theme
  (is (thrown-with-msg? Exception #"custom theme"
        (edit/set-theme "{:theme {:base :nord :bg \"#000\"} :nodes {}}" {:theme "nord"})))
  (is (thrown-with-msg? Exception #"custom theme"
        (edit/set-theme "{:theme {:base :nord} :nodes {}}" {:theme nil}))))

(deftest set-theme-refuses-unknown-names
  (is (thrown-with-msg? Exception #"unknown theme \"neon\""
        (edit/set-theme small-file {:theme "neon"})))
  (is (thrown-with-msg? Exception #"theme must be"
        (edit/set-theme small-file {:theme 3}))))

(deftest set-theme-on-an-empty-map
  (is (= "{:theme :nord}" (edit/set-theme "{}" {:theme "nord"}))))

(deftest set-theme-is-an-op
  (is (= :nord (:theme (clojure.edn/read-string
                        (:text (edit/apply-ops small-file [{:op "set-theme" :theme "nord"}])))))))

;; --- copy / paste (select mode's y y, x x, p p) -------------------------

(def clip-file
  (str "{:nodes {:web {:name \"Web\" :role [:active] :pos [1 2]}\n"
       "         :api {:name \"API\"}\n"
       "         :db nil\n"
       "         :mail {:name \"Mail\"}}\n"
       " :edges {[:web :api] {:direction :-> :name \"REST\"}\n"
       "         [:api :db] {:direction :->}\n"
       "         [:web :mail] nil}\n"
       " :boxes {:back {:components #{:api :inner} :type \"zone\"}\n"
       "         :inner {:components [:db]}}}"))

(defn- read-clip [s] (clojure.edn/read-string s))

(deftest copy-takes-box-contents-and-the-edges-among-them
  (let [clip (read-clip (:edn (edit/copy clip-file {:ids [{:section :boxes :id "back"}]})))]
    (is (= #{:api :db} (set (keys (:nodes clip)))))
    (is (= #{:back :inner} (set (keys (:boxes clip)))))
    (is (= {[:api :db] {:direction :->}} (:edges clip)))
    (is (= #{:api :inner} (get-in clip [:boxes :back :components])))
    (is (= [:db] (get-in clip [:boxes :inner :components])))))

(deftest copy-keeps-values-as-written-and-drops-dangling-edges
  (let [clip (read-clip (:edn (edit/copy clip-file {:ids [{:section :nodes :id "web"}
                                                    {:section :nodes :id "api"}]})))]
    (is (= {:web {:name "Web" :role [:active] :pos [1 2]} :api {:name "API"}} (:nodes clip)))
    (is (= {[:web :api] {:direction :-> :name "REST"}} (:edges clip)))
    (is (nil? (:boxes clip)))))

(deftest copy-lists-what-it-takes-in-file-order
  (is (= [{:section :nodes :id "api"} {:section :nodes :id "db"}
          {:section :boxes :id "back"} {:section :boxes :id "inner"}]
         (:ids (edit/copy clip-file {:ids [{:section :boxes :id "back"}]})))))

(deftest delete-selection-deletes-what-a-cut-takes-in-one-edit
  (let [ids [{:section "boxes" :id "back"} {:section "nodes" :id "web"}]
        targets (:ids (edit/copy clip-file {:ids ids}))
        one-by-one (:text (edit/apply-ops clip-file (mapv #(assoc % :op "delete" :section (name (:section %))) targets)))
        out (edit/apply-ops clip-file [{:op "delete-selection" :ids ids}])]
    ;; the same text as deleting each target in turn
    (is (= {:text one-by-one} out))
    (let [g (read-clip (:text out))]
      (is (= #{:mail} (set (keys (:nodes g)))))
      (is (nil? (get-in g [:boxes :back])))
      (is (empty? (filter (fn [[a b]] (or (#{:web :api :db} a) (#{:web :api :db} b))) (keys (:edges g)))))))
  (is (= {:error "nothing selected"} (edit/apply-ops clip-file [{:op "delete-selection" :ids []}])))
  (is (= {:error "unknown node \"nope\""}
         (edit/apply-ops clip-file [{:op "delete-selection" :ids [{:section "nodes" :id "nope"}]}]))))

(deftest copy-refuses-unknown-and-empty-selections
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown node \"nope\""
        (edit/copy clip-file {:ids [{:section :nodes :id "nope"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nothing selected"
        (edit/copy clip-file {:ids []}))))

(deftest paste-into-another-graph-keeps-ids
  (let [clip (:edn (edit/copy clip-file {:ids [{:section :boxes :id "back"}]}))
        out (edit/paste "{:nodes {:x nil}}" {:edn clip})
        data (read-clip out)]
    (is (= #{:x :api :db} (set (keys (:nodes data)))))
    (is (= {:components #{:api :inner} :type "zone"} (get-in data [:boxes :back])))
    (is (= {[:api :db] {:direction :->}} (:edges data)))))

(deftest paste-onto-existing-ids-appends-a-suffix-to-id-and-name
  (let [clip (:edn (edit/copy clip-file {:ids [{:section :nodes :id "web"} {:section :nodes :id "api"}]}))
        once (read-clip (edit/paste clip-file {:edn clip}))
        twice (read-clip (edit/paste (edit/paste clip-file {:edn clip}) {:edn clip}))]
    ;; :pos is dropped: the copy would sit right on the original
    (is (= {:name "Web-1" :role [:active]} (get-in once [:nodes :web-1])))
    (is (= {:name "API-1"} (get-in once [:nodes :api-1])))
    (is (= {:direction :-> :name "REST"} (get-in once [:edges [:web-1 :api-1]])))
    (is (= {:name "Web-2" :role [:active]} (get-in twice [:nodes :web-2])))
    (is (contains? (:edges twice) [:web-2 :api-2]))))

(deftest paste-renames-box-members-and-skips-ids-only-referenced
  (let [clip (:edn (edit/copy clip-file {:ids [{:section :boxes :id "inner"}]}))
        ;; :db-1 is not defined, but an edge names it: taken too
        target (str clip-file)
        out (read-clip (edit/paste (clojure.string/replace target "[:web :mail] nil" "[:web :mail] nil [:web :db-1] nil")
                                   {:edn clip}))]
    (is (= {:components [:db-2]} (get-in out [:boxes :inner-1])))
    (is (contains? (:nodes out) :db-2))))

(deftest paste-into-a-box-adds-the-top-level-elements-only
  (let [clip (:edn (edit/copy clip-file {:ids [{:section :boxes :id "inner"} {:section :nodes :id "mail"}]}))
        out (read-clip (edit/paste "{:nodes {:x nil} :boxes {:grp {:components [:x]}}}" {:edn clip :into "grp"}))]
    (is (= [:x :mail :inner] (get-in out [:boxes :grp :components])))
    (is (= [:db] (get-in out [:boxes :inner :components])))))

(deftest paste-into-a-box-without-components-starts-them
  (doseq [box ["nil" "{:type \"zone\"}"]]
    (let [out (read-clip (edit/paste (str "{:nodes {:x nil} :boxes {:grp " box "}}")
                                     {:edn "{:nodes {:a {} :b {}}}" :into "grp"}))]
      (is (= [:a :b] (get-in out [:boxes :grp :components])) box))))

(deftest paste-refuses-what-is-no-graph
  (doseq [s ["" "hello there" "[1 2]" "{:nodes {}}" "{:nodes [:a]}"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nothing to paste"
          (edit/paste clip-file {:edn s})) s)))

(deftest apply-ops-dispatches-paste
  (is (= {:text "{:nodes {:a nil :a-1 nil}}"}
         (edit/apply-ops "{:nodes {:a nil}}" [{:op "paste" :edn "{:nodes {:a nil}}"}]))))

(deftest paste-twice-never-reuses-a-defined-id
  ;; a-1 is defined but nothing references it
  (is (= "{:nodes {:a {} :a-1 {} :a-2 {:name \"A-2\"}}}"
         (edit/paste "{:nodes {:a {} :a-1 {}}}" {:edn "{:nodes {:a {:name \"A\"}}}"})))
  (is (= "{:boxes {:g {} :g-1 {} :g-2 {}}}"
         (edit/paste "{:boxes {:g {} :g-1 {}}}" {:edn "{:boxes {:g {}}}"}))))

(deftest copy-and-paste-skip-discarded-entries
  (let [src "{:nodes {:a {} #_#_ :z {} :q {}}}"]
    (is (= "{:nodes {:a {}\n         :q {}}}\n"
           (:edn (edit/copy src {:ids [{:section :nodes :id "a"} {:section :nodes :id "q"}]}))))
    (is (= [{:section :nodes :id "a"}] (:ids (edit/copy src {:ids [{:section :nodes :id "a"}]})))))
  (is (= "{:nodes {:x nil :b {}}}" (edit/paste "{:nodes {:x nil}}" {:edn "{:nodes {#_#_ :a {} :b {}}}"}))))

(deftest paste-refuses-a-clip-naming-a-node-and-a-box-alike
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"clipboard holds \"a\" as a node and as a box"
        (edit/paste "{:nodes {:a {}}}" {:edn "{:nodes {:a {}} :boxes {:a {}}}"}))))

(deftest ident-node-keeps-only-ids-that-read-back
  ;; a keyword is written only when the EDN reader gives the same id back;
  ;; anything else stays a string, so the file still parses
  (doseq [id ["a" "a/b" "api-v2" "x.y" "a?" "1" "/" "a/b/c"]]
    (is (keyword? (edit/ident-node id)) id))
  (doseq [id ["api/" "/a" "a/1" "a b" ":a"]]
    (is (= id (edit/ident-node id)) id)))

(deftest rename-to-a-trailing-slash-id-writes-valid-edn
  (let [{:keys [text]} (edit/apply-ops "{:nodes {:a nil}}"
                                       [{:op "rename" :section "nodes" :id "a" :to "api/"}])]
    (is (= {:nodes {"api/" nil}} (clojure.edn/read-string text)))))

(deftest edits-skip-discarded-forms-and-keep-their-text
  ;; #_ forms load fine (the reader drops them), so an edit must walk
  ;; past them too — and leave them in the file as written
  (doseq [[src want] [["{#_:theme :nodes {:a nil}}" {:nodes {:b nil}}]
                      ["{:nodes {#_:old :a nil}}" {:nodes {:b nil}}]
                      ["{:nodes {:a #_:x nil :c {:name \"C\"}}}" {:nodes {:b nil :c {:name "C"}}}]
                      ["{:nodes {:a nil #_#_ :z nil}\n :edges {#_[:q :r] [:a :a] nil}}"
                       {:nodes {:b nil} :edges {[:b :b] nil}}]]]
    (let [{:keys [text error]} (edit/apply-ops src [{:op "rename" :section "nodes" :id "a" :to "b"}])]
      (is (nil? error) src)
      (is (= want (clojure.edn/read-string text)) src)
      (is (= (count (re-seq #"#_" src)) (count (re-seq #"#_" (str text)))) src)))
  (let [src "{:nodes {:a #_:x {:name \"A\" #_:k :type \"t\"}}}"]
    (is (= {:nodes {:a {:name "B" :type "t"}}}
           (clojure.edn/read-string
            (:text (edit/apply-ops src [{:op "set-attr" :section "nodes" :id "a" :attr "name"
                                          :value "\"B\"" :fallback false}])))))
    (is (= {:nodes {:a {:name "A"}}}
           (clojure.edn/read-string
            (:text (edit/apply-ops src [{:op "del-attr" :section "nodes" :id "a" :attr "type"}])))))
    ;; a discard between key and value stays; the value goes
    (is (= "{:nodes {:a {:name \"A\" #_:k}}}"
           (:text (edit/apply-ops "{:nodes {:a {:name \"A\" :type #_:k \"t\"}}}"
                                  [{:op "del-attr" :section "nodes" :id "a" :attr "type"}])))))
  (let [{:keys [text]} (edit/apply-ops "{:nodes {#_:old :a nil :b #_:x nil}}"
                                       [{:op "delete" :section "nodes" :id "a"}])]
    (is (= {:nodes {:b nil}} (clojure.edn/read-string text))))
  (let [{:keys [text]} (edit/apply-ops "{#_:x :theme #_:y :nord :nodes {}}"
                                       [{:op "set-theme" :theme "dracula"}])]
    (is (= :dracula (:theme (clojure.edn/read-string text)))))
  ;; a discard holding the key's own text is no key
  (doseq [[src op want] [["{:nodes {:a {:type #_:type \"t\"}}}"
                          {:op "del-attr" :section "nodes" :id "a" :attr "type"} {:nodes {:a {}}}]
                         ["{:nodes {:a {:type #_[:type] \"t\"}}}"
                          {:op "del-attr" :section "nodes" :id "a" :attr "type"} {:nodes {:a {}}}]
                         ["{:nodes {:a {:type #_[:type #_:x] \"t\"}}}"
                          {:op "del-attr" :section "nodes" :id "a" :attr "type"} {:nodes {:a {}}}]
                         ["{:nodes {:a nil} :edges {[:a :b] #_[:a :b] nil}}"
                          {:op "delete" :section "edges" :id ["a" "b"]} {:nodes {:a nil} :edges {}}]
                         ["{:nodes {:a #_:a nil :b nil}}"
                          {:op "delete" :section "nodes" :id "a"} {:nodes {:b nil}}]
                         ["{:theme #_:theme :nord :nodes {}}"
                          {:op "set-theme" :theme ""} {:nodes {}}]
                         ;; a discard before the root map
                         ["#_:x {:nodes {:a nil}}"
                          {:op "rename" :section "nodes" :id "a" :to "b"} {:nodes {:b nil}}]
                         [";; c\n#_{:old 1}\n{:nodes {:a nil}}"
                          {:op "set-attr" :section "nodes" :id "a" :attr "name" :value "\"A\"" :fallback false}
                          {:nodes {:a {:name "A"}}}]
                         ["#_:x\n{:nodes {:a nil}\n :edges {}}"
                          {:op "add-node" :id "b"} {:nodes {:a nil :b nil} :edges {}}]]]
    (let [{:keys [text error]} (edit/apply-ops src [op])]
      (is (nil? error) src)
      (is (= want (try (clojure.edn/read-string text) (catch Exception e (ex-message e)))) src))))

(deftest apply-ops-rejects-attr-names-that-do-not-read-back
  (doseq [a ["api/" "/a" "a/1"]]
    (is (= {:error (str "invalid attribute name " (pr-str a))}
           (edit/apply-ops small-file [{:op "set-attr" :section "nodes" :id "a"
                                         :attr a :value "1" :fallback false}]))
        a)))

;; ---- promote a node to a box, demote a box to a node (#246)

(defn- read-edn [t] (clojure.edn/read-string t))

(deftest promote-turns-a-node-into-an-empty-box-keeping-edges-and-membership
  (let [f "{:nodes {:api {:name \"API\" ;; keep me\n :type \"service\" :pos [2 3]} :db nil}\n :edges {[:api :db] {:direction :->}}\n :boxes {:back {:pos [0 0] :components #{:api :db}}}}"
        out (edit/promote f {:id "api"})
        d (read-edn out)]
    (is (= {:db nil} (:nodes d)))
    (is (= {:name "API" :type "service" :pos [2 3] :components []} (get-in d [:boxes :api])))
    (is (= {[:api :db] {:direction :->}} (:edges d)) "the edge now ends at the box")
    (is (= #{:api :db} (get-in d [:boxes :back :components])) "still in its box")
    (is (clojure.string/includes? out ";; keep me") "the node's formatting comes along")
    (is (empty? (:warnings (graph/normalize d))))))

(deftest promote-a-node-without-attributes-or-boxes
  (is (= {:nodes {} :boxes {:a {:components []}}}
         (read-edn (edit/promote "{:nodes {:a nil}}" {:id "a"})))))

(deftest promote-refuses-unknown-and-ambiguous-ids
  (is (thrown-with-msg? Exception #"unknown node \"x\""
        (edit/promote "{:nodes {:a nil}}" {:id "x"})))
  (is (thrown-with-msg? Exception #"\"a\" is both a node and a box"
        (edit/promote "{:nodes {:a nil} :boxes {:a {:components []}}}" {:id "a"}))))

(deftest demote-turns-a-box-into-a-node-beside-its-members-connected-to-each
  (let [f (str "{:nodes {:api {:pos [1 1]} :db nil :ext nil}\n"
               " :edges {[:ext :back] {:direction :->} [:db :back] {:name \"x\"}}\n"
               " :boxes {:zone {:components #{:back :ext}}\n"
               "         :back {:name \"Backend\" :pos [4 0] :components #{:api :db :inner :gone}}\n"
               "         :inner {:components [:ghost]}}}")
        d (read-edn (edit/demote f {:id "back"}))]
    (is (= {:name "Backend" :pos [4 0]} (get-in d [:nodes :back])) "attributes stay, :components goes")
    (is (nil? (get-in d [:boxes :back])))
    (is (= #{:back :ext :api :db :inner} (set (get-in d [:boxes :zone :components])))
        "the members join the box the demoted one was in")
    (is (nil? (get-in d [:nodes :api :pos])) "a member's cell counted from the old box")
    (is (= {[:ext :back] {:direction :->} [:db :back] {:name "x"}
            [:back :api] nil [:back :inner] nil}
           (:edges d))
        "connected to each member it had no edge with yet; unknown members are dropped")
    (is (= [:ghost] (get-in d [:boxes :inner :components])) "a member box keeps its content")))

(deftest demote-a-top-level-box-puts-its-members-at-the-top
  (let [d (read-edn (edit/demote "{:nodes {:a nil :b nil}\n :boxes {:g {:components [:a :b]}}}" {:id "g"}))]
    (is (= {:a nil :b nil :g {}} (:nodes d)))
    (is (= {} (:boxes d)))
    (is (= {[:g :a] nil [:g :b] nil} (:edges d)))))

(deftest demote-refuses-unknown-and-ambiguous-ids
  (is (thrown-with-msg? Exception #"unknown box \"x\""
        (edit/demote "{:nodes {:a nil}}" {:id "x"})))
  (is (thrown-with-msg? Exception #"\"a\" is both a node and a box"
        (edit/demote "{:nodes {:a nil} :boxes {:a {:components []}}}" {:id "a"}))))

(deftest promote-then-demote-gives-the-graph-back
  (let [f "{:nodes {:api {:name \"API\" :type \"service\"} :db nil}\n :edges {[:api :db] {:direction :->}}\n :boxes {:back {:components [:api :db]}}}"
        back (-> f (edit/promote {:id "api"}) (edit/demote {:id "api"}))]
    (is (= (read-edn f) (read-edn back)))))

(deftest promote-and-demote-are-ops
  (is (= {:boxes {:a {:components []}} :nodes {}}
         (read-edn (:text (edit/apply-ops "{:nodes {:a nil}}" [{:op "promote" :id "a"}])))))
  (is (= {:nodes {:a {}} :boxes {}}
         (read-edn (:text (edit/apply-ops "{:boxes {:a {:components []}}}" [{:op "demote" :id "a"}]))))))

(def ^:private batch-file
  (str "{:nodes {:a {:pos [0 0] :x 1} ; first\n"
       "         #_:gone \"b\" {:name \"B\"}\n"
       "         :c nil\n"
       "         :d {#_#_:pos [9 9] :pos [1 1]}}\n"
       " :edges {[:a :b] {:direction :->}\n"
       "         [:c :d] nil}\n"
       " :boxes {:z {:components [:a] :pos [4 4]}}}"))

(def ^:private batch-ops
  [{:op "set-attr" :section "nodes" :id "a" :attr "pos" :value "[1 2]" :fallback false}
   {:op "set-attr" :section "nodes" :id "b" :attr "pos" :value "[3 4]" :fallback false}
   {:op "set-attr" :section "nodes" :id "c" :attr "pos" :value "[5 6]" :fallback false}
   {:op "set-attr" :section "nodes" :id "c" :attr "name" :value "plain" :fallback true}
   {:op "del-attr" :section "nodes" :id "a" :attr "x"}
   {:op "del-attr" :section "nodes" :id "d" :attr "pos"}
   {:op "set-attr" :section "edges" :id ["a" "b"] :attr "ends" :value "[nil [:top 3]]" :fallback false}
   {:op "set-attr" :section "edges" :id ["c" "d"] :attr "name" :value "e" :fallback true}
   {:op "del-attr" :section "boxes" :id "z" :attr "pos"}])

(deftest a-batch-of-attribute-edits-gives-what-one-by-one-gives
  (is (= {:text (reduce edit/apply-op batch-file batch-ops)}
         (edit/apply-ops batch-file batch-ops)))
  (testing "with other ops between them"
    (let [ops (-> (subvec batch-ops 0 3)
                  (conj {:op "add-node" :id "n"}
                        {:op "set-attr" :section "nodes" :id "n" :attr "pos" :value "[7 7]" :fallback false})
                  (into (subvec batch-ops 3)))]
      (is (= {:text (reduce edit/apply-op batch-file ops)} (edit/apply-ops batch-file ops)))))
  (testing "a failing op fails the batch with its own message"
    (doseq [bad [{:op "set-attr" :section "nodes" :id "nope" :attr "x" :value "1" :fallback false}
                 {:op "del-attr" :section "nodes" :id "b" :attr "x"}
                 {:op "set-attr" :section "nodes" :id "a" :attr "x" :value "[" :fallback false}
                 {:op "set-attr" :section "nodes" :id "a" :attr "no good" :value "1" :fallback false}]]
      (is (= (:error (edit/apply-ops batch-file [bad]))
             (:error (edit/apply-ops batch-file (conj batch-ops bad))))))))

(deftest a-batch-of-attribute-edits-parses-the-file-once
  ;; turning manual layout on writes a :pos per top-level element
  (let [parses (atom 0) zroot edit/zroot]
    (with-redefs [edit/zroot (fn [t] (swap! parses inc) (zroot t))]
      (edit/apply-ops batch-file batch-ops))
    (is (= 1 @parses))))
