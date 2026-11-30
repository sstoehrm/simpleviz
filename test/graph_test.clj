(ns graph-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [graph]
            [themes]))

(defn base []
  {:nodes {"a" {:name "A" :type "svc"} "b" {:name "B"}}
   :edges []
   :boxes []})

(deftest empty-input
  (let [g (graph/normalize {})]
    (is (= {} (:nodes g)))
    (is (= [] (:edges g)))
    (is (= [] (:boxes g)))
    (is (= [] (:warnings g)))))

(deftest non-map-root-warns
  (let [g (graph/normalize [1 2 3])]
    (is (= {} (:nodes g)))
    (is (= 1 (count (:warnings g))))))

(deftest node-name-falls-back-to-key
  (let [g (graph/normalize {:nodes {"a" {}}})]
    (is (= "a" (get-in g [:nodes "a" :name])))
    (is (= "" (get-in g [:nodes "a" :type])))))

(deftest numeric-name-type-coerced
  (let [g (graph/normalize {:nodes {"a" {:name 7 :type 3}}
                            :edges [{:nodes ["a" "a"] :name 1 :type 2}]
                            :boxes [{:name "x" :type 9 :components ["a"]}]})]
    (is (= "7" (get-in g [:nodes "a" :name])))
    (is (= "3" (get-in g [:nodes "a" :type])))
    (is (= "2" (:type (first (:edges g)))))
    (is (= "9" (:type (first (:boxes g)))))))

(deftest direction-forward
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a" "b"] :direction :->}]))]
    (is (= "a" (:source (first (:edges g)))))
    (is (= "b" (:target (first (:edges g)))))
    (is (= {:source false :target true} (:arrows (first (:edges g)))))))

(deftest direction-backward-swaps
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a" "b"] :direction :<-}]))]
    (is (= "b" (:source (first (:edges g)))))
    (is (= "a" (:target (first (:edges g)))))
    (is (= {:source false :target true} (:arrows (first (:edges g)))))))

(deftest direction-both-and-none
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a" "b"] :direction :<->}
                                                 {:nodes ["a" "b"]}]))]
    (is (= {:source true :target true} (:arrows (first (:edges g)))))
    (is (= {:source false :target false} (:arrows (second (:edges g)))))))

(deftest direction-as-string-accepted
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a" "b"] :direction "<->"}]))]
    (is (= {:source true :target true} (:arrows (first (:edges g)))))
    (is (= [] (:warnings g)))))

(deftest unknown-direction-warns-undirected
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a" "b"] :direction :=>}]))]
    (is (= 1 (count (:edges g))))
    (is (= {:source false :target false} (:arrows (first (:edges g)))))
    (is (= 1 (count (:warnings g))))))

(deftest edge-to-unknown-node-skipped
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a" "ghost"] :direction :->}]))]
    (is (= [] (:edges g)))
    (is (re-find #"ghost" (first (:warnings g))))))

(deftest edge-nodes-shape-enforced
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a"]}
                                                 {:nodes "ab"}
                                                 {}
                                                 {:nodes #{"a" "b"}}]))]
    (is (= [] (:edges g)))
    (is (= 4 (count (:warnings g))))))

(deftest nil-edge-entries-skipped
  (let [g (graph/normalize (assoc (base) :edges [nil {:nodes ["a" "b"]}]))]
    (is (= 1 (count (:edges g))))
    (is (= 1 (count (:warnings g))))))

(deftest wrong-collection-types-at-top-level
  (let [g1 (graph/normalize {:nodes {"a" {}} :edges {:oops 1}})
        g2 (graph/normalize {:nodes {"a" {}} :boxes "nope"})
        g3 (graph/normalize {:nodes [1 2 3]})]
    (is (and (= [] (:edges g1)) (= 1 (count (:warnings g1)))))
    (is (and (= [] (:boxes g2)) (= 1 (count (:warnings g2)))))
    (is (and (= {} (:nodes g3)) (= 1 (count (:warnings g3)))))))

(deftest components-vector-and-set-prefixed
  (let [gv (graph/normalize (assoc (base) :boxes [{:name "x" :components ["a" "b"]}]))
        gs (graph/normalize (assoc (base) :boxes [{:name "x" :components #{"a" "b"}}]))]
    (is (= ["n:a" "n:b"] (sort (:components (first (:boxes gv))))))
    (is (= ["n:a" "n:b"] (sort (:components (first (:boxes gs))))))
    (is (= "x" (get (:parent-of gv) "n:a")))))

(deftest non-collection-components-warn-empty
  (let [g1 (graph/normalize (assoc (base) :boxes [{:name "x" :components 42}]))
        g2 (graph/normalize (assoc (base) :boxes [{:name "x" :components "abc"}]))]
    (is (and (= [] (:components (first (:boxes g1)))) (= 1 (count (:warnings g1)))))
    (is (and (= [] (:components (first (:boxes g2)))) (= 1 (count (:warnings g2)))))))

(deftest boxes-nest
  (let [g (graph/normalize (assoc (base) :boxes [{:name "outer" :components ["inner"]}
                                                 {:name "inner" :components ["a"]}]))]
    (is (= ["b:inner"] (:components (first (:boxes g)))))
    (is (= "outer" (get (:parent-of g) "b:inner")))))

(deftest duplicate-membership-first-box-wins
  (let [g (graph/normalize (assoc (base) :boxes [{:name "x" :components ["a"]}
                                                 {:name "y" :components ["a" "b"]}]))]
    (is (= "x" (get (:parent-of g) "n:a")))
    (is (= ["n:b"] (:components (second (:boxes g)))))
    (is (= 1 (count (:warnings g))))))

(deftest unknown-component-warns
  (let [g (graph/normalize (assoc (base) :boxes [{:name "x" :components ["ghost"]}]))]
    (is (= [] (:components (first (:boxes g)))))
    (is (re-find #"ghost" (first (:warnings g))))))

(deftest box-cannot-contain-itself
  (let [g (graph/normalize (assoc (base) :boxes [{:name "x" :components ["x" "a"]}]))]
    (is (= ["n:a"] (:components (first (:boxes g)))))
    (is (= 1 (count (:warnings g))))))

(deftest containment-cycle-broken
  (let [g (graph/normalize (assoc (base) :boxes [{:name "x" :components ["y"]}
                                                 {:name "y" :components ["x"]}]))
        links (keep #(get (:parent-of g) (str "b:" %)) ["x" "y"])]
    (is (= 1 (count links)))
    (is (>= (count (:warnings g)) 1))))

(deftest duplicate-box-name-later-skipped
  (let [g (graph/normalize (assoc (base) :boxes [{:name "x" :components ["a"]}
                                                 {:name "x" :components ["b"]}]))]
    (is (= 1 (count (:boxes g))))
    (is (= 1 (count (:warnings g))))))

(deftest empty-or-missing-box-name-skipped
  (let [g (graph/normalize (assoc (base) :boxes [{:name "" :components ["a"]}
                                                 {:components ["b"]}]))]
    (is (= [] (:boxes g)))
    (is (= 2 (count (:warnings g))))))

(deftest keyword-identifiers-end-to-end
  (let [g (graph/normalize {:nodes {:api {}}
                            :edges [{:nodes [:api :api]}]
                            :boxes [{:name :backend :components [:api]}]})]
    (is (= ["api"] (keys (:nodes g))))
    (is (= "api" (get-in g [:nodes "api" :name])))
    (is (= 1 (count (:edges g))))
    (is (= "api" (:source (first (:edges g)))))
    (is (= "api" (:target (first (:edges g)))))
    (is (= 1 (count (:boxes g))))
    (is (= "backend" (:name (first (:boxes g)))))
    (is (= ["n:api"] (:components (first (:boxes g)))))
    (is (= "backend" (get (:parent-of g) "n:api")))
    (is (= [] (:warnings g)))))

(deftest edges-as-set-accepted
  (let [g (graph/normalize (assoc (base) :edges #{{:nodes ["a" "b"]}}))]
    (is (= 1 (count (:edges g))))
    (is (= "a" (:source (first (:edges g)))))
    (is (= "b" (:target (first (:edges g)))))
    (is (= [] (:warnings g)))))

;; ---- format v2: maps for boxes and edges ----

(deftest boxes-as-map-with-keyword-ids
  (let [g (graph/normalize {:nodes {:a {} :b {}}
                            :boxes {:x {:components #{:a}}
                                    :outer {:components [:x :b]}}})]
    (is (= 2 (count (:boxes g))))
    (is (= "outer" (get (:parent-of g) "b:x")))
    (is (= "outer" (get (:parent-of g) "n:b")))
    (is (= "x" (get (:parent-of g) "n:a")))
    (is (= [] (:warnings g)))))

(deftest box-map-value-name-is-display-label
  (let [g (graph/normalize {:boxes {:x {:name "Storage Zone"}}})]
    (is (= "x" (:name (first (:boxes g)))))
    (is (= "Storage Zone" (:label (first (:boxes g)))))
    (is (= "Storage Zone" (get-in (first (:boxes g)) [:attrs :name])))
    (is (= [] (:warnings g)))))

(deftest box-label-defaults-to-key
  (let [g (graph/normalize {:boxes {:x {:type "zone"} :y nil}
                            :nodes {"a" {}}})
        by-name (into {} (map (juxt :name identity)) (:boxes g))]
    (is (= "x" (:label (get by-name "x"))))
    (is (= "y" (:label (get by-name "y"))))))

(deftest box-numeric-label-coerced
  (let [g (graph/normalize {:boxes {:x {:name 7}}})]
    (is (= "7" (:label (first (:boxes g)))))))

(deftest vector-form-box-name-stays-identity-and-label
  (let [g (graph/normalize {:boxes [{:name "x" :type "zone"}]})]
    (is (= "x" (:name (first (:boxes g)))))
    (is (= "x" (:label (first (:boxes g)))))
    (is (= [] (:warnings g)))))

(deftest edges-reference-boxes-by-key-not-label
  (let [g (graph/normalize {:nodes {"a" {}}
                            :boxes {:x {:name "Fancy Label"}}
                            :edges [{:nodes ["a" :x] :direction :->}]})]
    (is (= 1 (count (:edges g))))
    (is (= "b:x" (:target-id (first (:edges g)))))
    (is (= [] (:warnings g)))))

(deftest box-map-nil-value-allowed
  (let [g (graph/normalize {:boxes {:x nil}})]
    (is (= "x" (:name (first (:boxes g)))))
    (is (= [] (:warnings g)))))

(deftest edges-as-map-keyed-by-endpoints
  (let [g (graph/normalize {:nodes {:a {} :b {} :c {}}
                            :edges {[:a :b] {:direction :-> :name "x"}
                                    [:b :c] nil}})]
    (is (= 2 (count (:edges g))))
    (is (= "a" (:source (first (:edges g)))))
    (is (= {:source false :target true} (:arrows (first (:edges g)))))
    (is (= {:source false :target false} (:arrows (second (:edges g)))))
    (is (= [] (:warnings g)))))

(deftest edge-map-ids-deterministic-sorted
  (let [g (graph/normalize {:nodes {:a {} :b {} :c {}}
                            :edges {[:b :c] {} [:a :c] {}}})]
    (is (= ["a" "c"] [(:source (first (:edges g))) (:target (first (:edges g)))]))
    (is (= "e0" (:id (first (:edges g)))))))

(deftest edge-map-bad-keys-and-values
  (let [g (graph/normalize {:nodes {:a {} :b {}}
                            :edges {:oops {} [:a :b] "nope"}})]
    (is (= [] (:edges g)))
    (is (= 2 (count (:warnings g))))))

(deftest edge-map-nodes-in-value-ignored
  (let [g (graph/normalize {:nodes {:a {} :b {}}
                            :edges {[:a :b] {:nodes [:b :a]}}})]
    (is (= "a" (:source (first (:edges g)))))
    (is (= 1 (count (:warnings g))))))

(deftest reversed-edge-pair-warns
  (let [g (graph/normalize {:nodes {:a {} :b {}}
                            :edges [{:nodes [:a :b]} {:nodes [:b :a]}]})]
    (is (= 2 (count (:edges g))))
    (is (= 1 (count (:warnings g))))
    (is (re-find #"same connection" (first (:warnings g))))))

(deftest node-edges-carry-prefixed-ids
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a" "b"] :direction :->}]))]
    (is (= "n:a" (:source-id (first (:edges g)))))
    (is (= "n:b" (:target-id (first (:edges g)))))))

(deftest box-endpoints-resolve
  (let [g (graph/normalize {:nodes {"web" {}}
                            :boxes {:backend {:components #{}}
                                    :storage {:components #{}}}
                            :edges {["web" :backend] {:direction :->}
                                    [:backend :storage] {}}})]
    (let [by-target (into {} (map (juxt :target identity)) (:edges g))]
      (is (= [] (:warnings g)))
      (is (= "b:backend" (:target-id (get by-target "backend"))))
      (is (= "n:web" (:source-id (get by-target "backend"))))
      (is (= "b:backend" (:source-id (get by-target "storage"))))
      (is (= "b:storage" (:target-id (get by-target "storage")))))))

(deftest direction-swap-swaps-ids-too
  (let [g (graph/normalize {:nodes {"web" {}}
                            :boxes {:backend {}}
                            :edges {["web" :backend] {:direction :<-}}})
        e (first (:edges g))]
    (is (= "backend" (:source e)))
    (is (= "b:backend" (:source-id e)))
    (is (= "n:web" (:target-id e)))))

(deftest ambiguous-endpoint-gets-node-with-warning
  (let [g (graph/normalize {:nodes {"x" {} "a" {}}
                            :boxes {:x {}}
                            :edges {["a" "x"] {}}})]
    (is (= "n:x" (:target-id (first (:edges g)))))
    (is (some (fn [w] (.contains w "names both a node and a box"))
              (:warnings g)))))

(deftest ambiguity-warns-once-per-name
  (let [g (graph/normalize {:nodes {"x" {} "a" {} "b" {}}
                            :boxes {:x {}}
                            :edges {["a" "x"] {} ["b" "x"] {} ["x" "x"] {}}})]
    (is (= 1 (count (filter (fn [w] (.contains w "names both a node and a box"))
                            (:warnings g)))))))

(deftest unknown-endpoint-wording
  (let [g (graph/normalize (assoc (base) :edges [{:nodes ["a" "ghost"]}]))]
    (is (= [] (:edges g)))
    (is (some (fn [w] (.contains w "unknown node or box: ghost")) (:warnings g)))))

(deftest edge-to-own-content-is-skipped
  (let [g (graph/normalize {:nodes {"api" {} "db" {}}
                            :boxes {:backend {:components #{"api" :storage}}
                                    :storage {:components #{"db"}}}
                            :edges {[:backend "api"] {}      ; direct member
                                    [:backend "db"] {}       ; transitive member
                                    [:backend :storage] {}   ; nested box
                                    [:backend :backend] {}}})] ; box self-loop
    (is (= [] (:edges g)))
    (is (= 4 (count (filter (fn [w] (.contains w "skipped")) (:warnings g)))))))

(deftest containment-checked-in-both-directions
  (let [g (graph/normalize {:nodes {"api" {}}
                            :boxes {:backend {:components #{"api"}}}
                            :edges {["api" :backend] {:direction :->}}})]
    (is (= [] (:edges g)))
    (is (some (fn [w] (.contains w "backend contains api")) (:warnings g)))))

(deftest node-self-loop-still-allowed
  (let [g (graph/normalize {:nodes {"a" {}} :edges {["a" "a"] {:direction :<->}}})]
    (is (= 1 (count (:edges g))))
    (is (= [] (:warnings g)))))

(deftest sibling-box-edge-not-skipped
  (let [g (graph/normalize {:nodes {"a" {} "b" {}}
                            :boxes {:x {:components #{"a"}} :y {:components #{"b"}}}
                            :edges {[:x :y] {}}})]
    (is (= 1 (count (:edges g))))
    (is (= [] (:warnings g)))))

(deftest namespaced-keywords-keep-their-namespace
  (let [g (graph/normalize
           {:nodes {:backend.server/database {}
                    :frontend/database {}}
            :edges [{:nodes [:frontend/database :backend.server/database]}]
            :boxes {:backend/core {:components [:backend.server/database]}}})]
    (is (= #{"backend.server/database" "frontend/database"} (set (keys (:nodes g)))))
    (is (= ["frontend/database" "backend.server/database"]
           ((juxt :source :target) (first (:edges g)))))
    (is (= "backend/core" (:name (first (:boxes g)))))
    (is (= ["n:backend.server/database"] (:components (first (:boxes g)))))
    (is (= [] (:warnings g)))))

(deftest theme-absent-adds-no-key
  (is (not (contains? (graph/normalize {:nodes {"a" {}}}) :theme))))

(deftest theme-by-name-resolves-to-the-built-in
  (let [g (graph/normalize {:theme :nord})]
    (is (= (:nord themes/THEMES) (:theme g)))
    (is (= [] (:warnings g))))
  (is (= (:nord themes/THEMES) (:theme (graph/normalize {:theme "nord"})))))

(deftest theme-map-overrides-its-base
  (let [g (graph/normalize {:theme {:base :nord :bg "#fdf6e3" :node-lightness 40}})]
    (is (= (assoc (:nord themes/THEMES) :bg "#fdf6e3" :node-lightness 40) (:theme g)))
    (is (= [] (:warnings g)))))

(deftest theme-map-inherits-syntax-colors-from-its-base
  (let [g (graph/normalize {:theme {:base :nord :syntax-string "#123456"}})]
    (is (= (assoc (:nord themes/THEMES) :syntax-string "#123456") (:theme g)))
    (is (= [] (:warnings g)))))

(deftest theme-map-base-defaults-to-light
  (is (= (assoc (:light themes/THEMES) :accent "rgb(1, 2, 3)")
         (:theme (graph/normalize {:theme {:accent "rgb(1, 2, 3)"}})))))

(deftest theme-string-keys-work-like-keywords
  (is (= (assoc (:dracula themes/THEMES) :edge "#123")
         (:theme (graph/normalize {:theme {"base" "dracula" "edge" "#123"}})))))

(deftest theme-unknown-name-warns-and-is-ignored
  (let [g (graph/normalize {:theme :neon})]
    (is (not (contains? g :theme)))
    (is (= 1 (count (:warnings g))))
    (is (str/starts-with? (first (:warnings g)) ":theme: unknown theme \"neon\" (built-in: light, dark, print,"))
    (is (str/includes? (first (:warnings g)) "tabak-dark)"))))

(deftest theme-wrong-type-warns-and-is-ignored
  (let [g (graph/normalize {:theme 3})]
    (is (not (contains? g :theme)))
    (is (= [":theme must be a theme name or a map, ignoring it"] (:warnings g)))))

(deftest theme-unknown-base-falls-back-to-light
  (let [g (graph/normalize {:theme {:base :neon :bg "#000"}})]
    (is (= (assoc (:light themes/THEMES) :bg "#000") (:theme g)))
    (is (= [":theme: unknown base \"neon\", using light"] (:warnings g)))))

(deftest theme-bad-keys-and-values-are-dropped-one-warning-each
  (let [g (graph/normalize {:theme {:base :nord
                                    :glow "#fff"
                                    :bg "blue"
                                    :edge 3
                                    :node-lightness 140
                                    :box-fill-alpha 2
                                    :accent "#b58900"}})]
    (is (= (assoc (:nord themes/THEMES) :accent "#b58900") (:theme g)))
    (is (= 5 (count (:warnings g))))
    (is (= #{":theme: unknown key :glow, ignored"
             ":theme :bg: expected a color (#hex, rgb(), hsl()), ignored"
             ":theme :edge: expected a color (#hex, rgb(), hsl()), ignored"
             ":theme :node-lightness: expected a number from 0 to 100, ignored"
             ":theme :box-fill-alpha: expected a number from 0 to 1, ignored"}
           (set (:warnings g))))))

(deftest theme-color-forms
  (doseq [c ["#abc" "#abcd" "#aabbcc" "#aabbccdd" "rgb(1, 2, 3)" "rgba(1,2,3,.5)"
             "hsl(200 50% 40%)" "hsla(200, 50%, 40%, 0.5)" "rgb(1 2 3 / 50%)"]]
    (is (= [] (:warnings (graph/normalize {:theme {:bg c}}))) c))
  (doseq [c ["blue" "#ab" "#abcde" "url(x)" "" "rgb(1, 2, 3" 7 nil
             "hsl(210, 50, 40)" "rgb(0 0 0 0.5)" "rgb()" "rgb(foo)"]]
    (is (= 1 (count (:warnings (graph/normalize {:theme {:bg c}})))) (pr-str c))))

(deftest every-built-in-theme-passes-validation
  (doseq [n themes/NAMES]
    (is (= [] (:warnings (graph/normalize {:theme (assoc (get themes/THEMES n) :base n)})))
        (name n))))

(deftest theme-name-marks-a-built-in-named-by-the-file
  (is (= "nord" (:theme-name (graph/normalize {:theme :nord}))))
  (is (= "one-dark" (:theme-name (graph/normalize {:theme "one-dark"}))))
  (is (not (contains? (graph/normalize {:theme {:base :nord}}) :theme-name)))
  (is (not (contains? (graph/normalize {:theme :neon}) :theme-name)))
  (is (not (contains? (graph/normalize {}) :theme-name))))

(deftest grid-only-warns-now
  ;; the grid layout is gone: :grid places nothing, stays an attribute
  (let [g (graph/normalize {:nodes {:a {:grid [0 0]} :b {}}
                            :boxes {:x {:grid [1 0] :components #{:b}}}})]
    (is (= ["node \"a\": :grid no longer places anything (the grid layout is gone), ignored"
            "box \"x\": :grid no longer places anything (the grid layout is gone), ignored"]
           (:warnings g)))
    (is (= [0 0] (get-in g [:nodes "a" :attrs :grid])))
    (is (not (contains? (get-in g [:nodes "a"]) :grid)))
    (is (not (contains? (first (:boxes g)) :grid)))))

(deftest only-the-layered-layout-is-left
  (is (empty? (:warnings (graph/normalize {:layout :layered}))))
  (is (empty? (:warnings (graph/normalize {:layout "layered"}))))
  (is (not (contains? (graph/normalize {:layout :layered}) :layout)))
  (let [g (graph/normalize {:layout :compact})]
    (is (not (contains? g :layout)))
    (is (= [":layout :compact: every graph is laid out layered now, ignored"] (:warnings g)))))


(deftest pos-places-top-level-nodes-and-boxes
  (let [g (graph/normalize {:nodes {:a {:pos [3 2]} :b {} :c {}}
                            :boxes {:x {:pos [0 10] :components #{:b}}}})]
    (is (empty? (:warnings g)))
    (is (= [3 2] (get-in g [:nodes "a" :pos])))
    (is (= [0 10] (:pos (first (:boxes g)))))
    (is (nil? (get-in g [:nodes "c" :pos])))))

(deftest pos-places-nested-elements-inside-placed-boxes
  ;; a nested :pos counts when every box around it has one too
  (let [g (graph/normalize {:nodes {:a {:pos [1 1]} :b {:pos [2 0]} :c {}}
                            :boxes {:x {:pos [0 0] :components #{:a :y}}
                                    :y {:pos [3 4] :components #{:b :c}}}})]
    (is (empty? (:warnings g)))
    (is (= [1 1] (get-in g [:nodes "a" :pos])))
    (is (= [2 0] (get-in g [:nodes "b" :pos])))
    (is (= [3 4] (:pos (first (filter #(= "y" (:name %)) (:boxes g))))))))

(deftest pos-warns-when-its-box-has-none-or-malformed
  (let [g (graph/normalize {:nodes {:a {:pos [1 1]} :b {:pos [-1 0]} :c {:pos "x"} :d {:pos [1.5 2]} :e {:pos [0 0]}}
                            :boxes {:x {:components #{:a :y}}
                                    :y {:pos [2 2] :components #{:e}}}})]
    (is (nil? (get-in g [:nodes "a" :pos])))
    (is (nil? (get-in g [:nodes "b" :pos])))
    (is (nil? (:pos (first (filter #(= "y" (:name %)) (:boxes g))))))
    (is (nil? (get-in g [:nodes "e" :pos])) "y's :pos is ignored, so is what's in it")
    (is (= #{"node \"a\": :pos inside box \"x\" needs \"x\" placed by a :pos too, ignored"
             "node \"b\": :pos must be [col row], whole numbers from 0 to 10000, ignored"
             "node \"c\": :pos must be [col row], whole numbers from 0 to 10000, ignored"
             "node \"d\": :pos must be [col row], whole numbers from 0 to 10000, ignored"
             "box \"y\": :pos inside box \"x\" needs \"x\" placed by a :pos too, ignored"
             "node \"e\": :pos inside box \"y\" needs \"y\" placed by a :pos too, ignored"}
           (set (:warnings g))))))

(deftest ends-put-an-edge-s-ends-on-a-side-by-element
  ;; in the order of the edge's key, whatever its direction
  (let [g (graph/normalize {:nodes {:a {} :b {}}
                            :boxes {:x {}}
                            :edges {[:a :b] {:direction :<- :ends [[:right 10] nil]}
                                    [:b :x] {:ends [nil ["top" 25.5]]}
                                    [:a :x] {:ends [nil nil]}}})
        by-key (fn [k] (first (filter #(= (mapv name k) (:nodes (:attrs %))) (:edges g))))]
    (is (empty? (:warnings g)))
    (is (= {"n:a" ["right" 10]} (:ends (by-key [:a :b]))))
    (is (= {"b:x" ["top" 25.5]} (:ends (by-key [:b :x]))))
    (is (= {} (:ends (by-key [:a :x]))))))

(deftest ends-warn-when-malformed
  (let [g (graph/normalize {:nodes {:a {} :b {} :c {} :d {} :e {}}
                            :edges {[:a :b] {:ends [[:middle 10] nil]}
                                    [:a :c] {:ends [[:right -5] nil]}
                                    [:a :d] {:ends "x"}
                                    [:b :c] {:ends [[:right 10]]}
                                    [:b :d] {:ends [[5 10] nil]}
                                    [:c :d] {:ends [[:top ##NaN] nil]}
                                    [:c :e] {:ends [nil [:top ##Inf]]}}})
        msg (fn [a b] (str "edge [" a " " b "]: :ends must be [end end], each nil or [side offset] — "
                           "side :top, :right, :bottom or :left, offset a number from 0 to 100000 — ignored"))]
    (is (every? #(= {} (:ends %)) (:edges g)))
    (is (= #{(msg "a" "b") (msg "a" "c") (msg "a" "d") (msg "b" "c") (msg "b" "d") (msg "c" "d") (msg "c" "e")}
           (set (:warnings g))))))

(deftest highlight-takes-true-or-false
  (let [g (graph/normalize {:nodes {:a {:highlight true} :b {:highlight false} :c {:highlight "yes"}}
                            :edges {[:a :b] {:highlight 1}}
                            :boxes {:x {:highlight :on :components #{:c}}}})]
    (is (= #{"node \"c\": :highlight must be true or false, ignored"
             "edge [a b]: :highlight must be true or false, ignored"
             "box \"x\": :highlight must be true or false, ignored"}
           (set (:warnings g))))))
