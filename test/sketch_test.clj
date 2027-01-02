(ns sketch-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.edn :as edn]
            [clojure.string]
            [edit]
            [graph]
            [sketch]
            [steps]))

(deftest a-size-is-two-whole-numbers-of-pixels
  (is (= [64 64] (sketch/size {:sketch-size [64 64]})))
  (is (= sketch/DEFAULT-SIZE (sketch/size {})))
  (is (= [1920 1080] (sketch/size {:sketch-size [1920 1080]})))
  (is (every? sketch/size? (concat sketch/SQUARES sketch/RECTANGLES)) "what the page offers")
  (doseq [bad [[64] [0 10] [64 2000] "64x64" [64.5 10] [7 7]]]
    (is (= sketch/DEFAULT-SIZE (sketch/size {:sketch-size bad})) (pr-str bad))))

(deftest the-page-has-the-sizes-proportions
  (is (= [400 400] (mapv long (sketch/page [16 16]))))
  (is (= [400 300] (mapv long (sketch/page [160 120]))))
  (is (= [300 400] (mapv long (sketch/page [180 240])))))

(deftest every-shape-has-what-it-is-drawn-from
  (doseq [ok [{:shape :rect :at [0 0] :size [10 10]}
              {:shape "ellipse" :at [0 0] :size [10 10] :text "x" :fill true :color "#fff"}
              {:shape :text :at [1 2] :text "hi" :font-size 20}
              {:shape :line :from [0 0] :to [5 5]}
              {:shape :arrow :from [0 0] :to [5 5]}
              {:shape :image :src "img/a.png" :at [0 0] :size [10 10]}
              {:shape :pen :points [[0 0] [1.5 2]]}]]
    (is (nil? (sketch/problem ok)) (pr-str ok)))
  (doseq [[bad why] [[{:shape :star} ":shape must be one of"]
                     ["x" "must be a map"]
                     [{:shape :rect :at [0] :size [1 1]} ":at must be"]
                     [{:shape :rect :at [0 0] :size [0 1]} ":size must be"]
                     [{:shape :text :at [0 0]} ":text must be"]
                     [{:shape :line :from [0 0]} ":to must be"]
                     [{:shape :image :at [0 0] :size [1 1] :src "a.txt"} ":src must"]
                     [{:shape :pen :points [[0 0]]} ":points must"]]]
    (is (clojure.string/includes? (str (sketch/problem bad)) why) (pr-str bad))))

(defn- warnings [edn-text] (:warnings (graph/normalize (edn/read-string edn-text))))

(deftest a-sketch-that-cannot-show-warns
  (is (= [] (warnings "{:nodes {:a {:sketch [] :sketch-size [64 64] :sync \"a.png\"}}}")))
  (is (= ["node \"a\": :sketch object 2: :size must be [width height], above 0; not drawn"]
         (warnings "{:nodes {:a {:sketch [{:shape :rect :at [0 0] :size [1 1]} {:shape :rect :at [0 0]}]}}}")))
  (is (= ["node \"a\": :sketch-size must be [width height] in pixels, whole numbers from 8 to 1920; shown at 240 × 180"]
         (warnings "{:nodes {:a {:sketch [] :sketch-size [1 1]}}}")))
  (is (= ["node \"a\": :sync must name a .png or .svg file"]
         (warnings "{:nodes {:a {:sketch [] :sync \"a.jpg\"}}}")))
  (is (= ["node \"a\": the :sketch shows instead of the :image"]
         (warnings "{:nodes {:a {:sketch [] :image \"x.png\"}}}")))
  (is (= ["box \"b\": :sketch shows in nodes only"]
         (warnings "{:nodes {:a {}} :boxes {:b {:sketch [] :components [:a]}}}")))
  (is (= ["node \"a\": :sketch object 1: :color must be a color like \"#1971c2\""]
         (warnings "{:nodes {:a {:sketch [{:shape :text :at [0 0] :text \"x\" :color \"red\"}]}}}"))))

(deftest attributes-that-only-share-the-name-stay-ordinary
  (is (= [] (warnings "{:nodes {:a {:sketch \"see wiki\" :sync true :sketch-size 3}}}"))))

(def two "[{:shape :rect :at [0 0] :size [10 10]} {:shape :text :at [1 1] :text \"a, b\"}]")

(deftest a-sketch-is-written-an-object-a-line
  (is (= (str "{:nodes {:a {:name \"A\" ; mine\n"
              "             :sketch [{:shape :rect :at [0 0] :size [10 10]}\n"
              "                      {:shape :text :at [1 1] :text \"a, b\"}]}}}")
         (edit/apply-op "{:nodes {:a {:name \"A\" ; mine\n             :sketch []}}}"
                        {:op "set-attr" :section "nodes" :id "a" :attr "sketch" :value two})))
  (is (= "{:nodes {:a {:sketch []}}}"
         (edit/apply-op "{:nodes {:a nil}}" {:op "set-attr" :section "nodes" :id "a" :attr "sketch" :value "[]"}))))

(deftest a-sketch-edited-at-a-step-is-that-steps
  (let [text "{:nodes {:a {:sketch [{:shape :rect :at [0 0] :size [10 10]}]}} :steps [{:name \"one\" :edits []}]}"
        {out :text} (steps/apply-ops text [{:op "set-attr" :section "nodes" :id "a" :attr "sketch" :value two}] 1)]
    (is (= 1 (count (get-in (edn/read-string out) [:nodes :a :sketch]))))
    (is (= (edn/read-string two) (get-in (steps/state-of out 1) [:nodes :a :sketch])))))
