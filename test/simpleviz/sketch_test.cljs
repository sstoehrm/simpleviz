(ns simpleviz.sketch-test
  (:require ["node:test" :refer [test]]
            ["node:assert/strict$default" :as assert]
            [sketch :as fmt]
            [simpleviz.sketch :as sk]
            [simpleviz.svg :as svg]))

;; a glyph is half its font's size wide
(defn- measure [text font] (* 0.5 (js/parseFloat font) (count text)))

(def rect {:shape "rect" :at [10 20] :size [100 50]})
(def line {:shape "line" :from [0 0] :to [100 0]})
(def pen {:shape "pen" :points [[0 0] [10 10] [20 0]]})
(def label {:shape "text" :at [10 10] :text "abcd" :font-size 20})

(test "the shared format reads the page's JSON objects"
  (fn []
    (assert/ok (nil? (fmt/problem rect)))
    (assert/ok (some? (fmt/problem {:shape "rect" :at [1 2]})))
    (assert/ok (nil? (fmt/problem {:shape "image" :src "a.png" :at [0 0] :size [1 1]})))
    (assert/deepEqual (fmt/size {:sketch-size [64 64]}) [64 64])
    (assert/deepEqual (fmt/page [160 120]) [400 300])))

(test "bounds of every shape"
  (fn []
    (assert/deepEqual (sk/bounds rect measure) {:x 10 :y 20 :w 100 :h 50})
    (assert/deepEqual (sk/bounds {:shape "arrow" :from [50 60] :to [10 70]} measure) {:x 10 :y 60 :w 40 :h 10})
    (assert/deepEqual (sk/bounds pen measure) {:x 0 :y 0 :w 20 :h 10})
    ;; 4 glyphs of 10, a line of 20 * 1.25
    (assert/deepEqual (sk/bounds label measure) {:x 10 :y 10 :w 40 :h 25})))

(test "a hit is the topmost object there, lines by their distance, undrawable ones never"
  (fn []
    (let [objs [rect line {:shape "ellipse" :at [10 20] :size [100 50]} {:shape "star"}]]
      (assert/equal (sk/hit objs 60 45 4 measure) 2)
      ;; the corner is outside the ellipse, in the rectangle
      (assert/equal (sk/hit objs 12 22 4 measure) 0)
      (assert/equal (sk/hit objs 50 3 4 measure) 1)
      (assert/ok (nil? (sk/hit objs 300 300 4 measure))))))

(test "moving keeps whole numbers and the object's middle on the page"
  (fn []
    (assert/deepEqual (:at (first (sk/move [rect] 5.4 -3 [400 300] measure))) [15 17])
    (assert/deepEqual (:at (first (sk/move [rect] -500 0 [400 300] measure))) [-50 20])
    (let [l (first (sk/move [line] 10 10 [400 300] measure))]
      (assert/deepEqual [(:from l) (:to l)] [[10 10] [110 10]]))
    (assert/deepEqual (:points (first (sk/move [pen] 1 1 [400 300] measure))) [[1 1] [11 11] [21 1]])))

(test "handles: corners, a line's ends, a text's size, none for a pen stroke"
  (fn []
    (assert/deepEqual (mapv :id (sk/handles rect measure)) ["nw" "ne" "sw" "se"])
    (assert/deepEqual (mapv :id (sk/handles line measure)) ["from" "to"])
    (assert/deepEqual (mapv :id (sk/handles label measure)) ["se"])
    (assert/deepEqual (sk/handles pen measure) [])))

(test "dragging a handle resizes, never to nothing or inside out"
  (fn []
    (let [r (sk/resize rect "se" 60 40 false measure)]
      (assert/deepEqual [(:at r) (:size r)] [[10 20] [50 20]]))
    (let [r (sk/resize rect "nw" 0 10 false measure)]
      (assert/deepEqual [(:at r) (:size r)] [[0 10] [110 60]]))
    (let [r (sk/resize rect "nw" 500 500 false measure)]
      (assert/deepEqual [(:at r) (:size r)] [[106 66] [4 4]]))
    (assert/deepEqual (:to (sk/resize line "to" 5 6 false measure)) [5 6])
    ;; keep: a picture's proportions
    (assert/deepEqual (:size (sk/resize rect "se" 210 40 true measure)) [200 100])
    (assert/equal (:font-size (sk/resize label "se" 0 60 false measure)) 40)))

(test "what a drag with a tool draws; a click a shape of the usual size"
  (fn []
    (assert/deepEqual (sk/drawn "rect" [[50 60] [10 20]] [400 300]) {:shape "rect" :at [10 20] :size [40 40]})
    (assert/deepEqual (sk/drawn "rect" [[50 60] [50 60]] [400 300]) {:shape "rect" :at [0 30] :size [100 60]})
    (assert/deepEqual (sk/drawn "arrow" [[0 0] [30 40]] [400 300]) {:shape "arrow" :from [0 0] :to [30 40]})
    (assert/ok (nil? (sk/drawn "line" [[5 5] [6 5]] [400 300])))
    ;; points on the way between two others go
    (assert/deepEqual (sk/drawn "pen" [[0 0] [5 0.1] [10 0] [10 10]] [400 300]) {:shape "pen" :points [[0 0] [10 0] [10 10]]})))

(test "order: front and back"
  (fn []
    (assert/deepEqual (sk/to-front ["a" "b" "c"] [0]) ["b" "c" "a"])
    (assert/deepEqual (sk/to-back ["a" "b" "c"] [2]) ["c" "a" "b"])
    ;; several keep their order among themselves
    (assert/deepEqual (sk/to-front ["a" "b" "c" "d"] [0 2]) ["b" "d" "a" "c"])
    (assert/deepEqual (sk/to-back ["a" "b" "c" "d"] [1 3]) ["b" "d" "a" "c"])
    (assert/deepEqual (sk/without ["a" "b" "c"] [0 2]) ["b"])
    (assert/deepEqual (sk/replaced ["a" "b" "c"] [0 2] ["x" "y"]) ["x" "b" "y"])))

(test "several are resized together by the corners of the frame around them"
  (fn []
    (let [a {:shape "rect" :at [10 10] :size [20 20]}
          b {:shape "line" :from [50 10] :to [110 60]}
          t {:shape "text" :at [10 40] :text "ab" :font-size 10}
          both [a b t]]
      (assert/deepEqual (sk/frame both measure) {:x 10 :y 10 :w 100 :h 50})
      (assert/deepEqual (mapv :id (sk/frame-handles both measure)) ["nw" "ne" "sw" "se"])
      (assert/deepEqual (sk/resize-all both "se" 210 60 false measure)
                        [{:shape "rect" :at [10 10] :size [40 20]} {:shape "line" :from [90 10] :to [210 60]}
                         {:shape "text" :at [10 40] :text "ab" :font-size 10}])
      ;; keep: the larger of the two directions counts, for both
      (assert/deepEqual (sk/resize-all both "se" 210 60 true measure)
                        [{:shape "rect" :at [10 10] :size [40 40]} {:shape "line" :from [90 10] :to [210 110]}
                         {:shape "text" :at [10 70] :text "ab" :font-size 20}])
      ;; the corner across stays
      (assert/deepEqual (:at (first (sk/resize-all both "nw" 60 35 false measure))) [60 35])
      ;; a picture keeps its proportions
      (assert/deepEqual (:size (second (sk/resize-all [a {:shape "image" :src "a.png" :at [40 10] :size [20 10]}] "se" 110 30 false measure))) [40 20])
      ;; never inside out, and a flat frame stays flat
      (assert/deepEqual (sk/frame (sk/resize-all [a b] "se" -500 -500 false measure) measure) {:x 10 :y 10 :w 4 :h 4})
      (assert/deepEqual (sk/resize-all [line line] "se" 200 90 false measure)
                        (let [l {:shape "line" :from [0 0] :to [200 0]}] [l l])))))

(test "zooming keeps the point under the pointer and stays inside the whole"
  (fn []
    (let [base {:x -10 :y -10 :w 400 :h 200}]
      (assert/deepEqual (sk/zoomed base base 90 40 2) {:w 200 :h 100 :x 40 :y 15})
      ;; at a corner, and out again past all of it
      (assert/deepEqual (sk/zoomed base base -10 -10 2) {:w 200 :h 100 :x -10 :y -10})
      (assert/ok (nil? (sk/zoomed {:x 40 :y 15 :w 200 :h 100} base 90 40 0.5)))
      (assert/equal (:w (sk/zoomed base base 0 0 1000)) 25)
      (assert/deepEqual (sk/panned {:x 40 :y 15 :w 200 :h 100} base 999 -999) {:x 190 :y -10 :w 200 :h 100}))))

(test "an area takes what is wholly inside, dragged from any corner"
  (fn []
    (let [objs [rect line {:shape "star"} pen label]]
      (assert/deepEqual (sk/in-area objs [-1 -1] [115 75] measure) [0 1 3 4])
      (assert/deepEqual (sk/in-area objs [115 75] [-1 -1] measure) [0 1 3 4])
      ;; the rectangle and the line stick out
      (assert/deepEqual (sk/in-area objs [60 40] [0 0] measure) [3 4])
      (assert/deepEqual (sk/in-area objs [200 200] [200 200] measure) []))))

(test "several move as one, stopped when the first middle reaches the page's edge"
  (fn []
    (let [near {:shape "rect" :at [0 0] :size [20 20]}
          far {:shape "rect" :at [100 50] :size [20 20]}]
      (assert/deepEqual (mapv :at (sk/move [near far] 5 7 [400 300] measure)) [[5 7] [105 57]])
      (assert/deepEqual (mapv :at (sk/move [near far] -50 0 [400 300] measure)) [[-10 0] [90 50]])
      ;; on a page smaller than they are apart they stay
      (assert/deepEqual (mapv :at (sk/move [near far] 5 0 [50 300] measure)) [[0 0] [100 50]]))))

(test "objects as EDN: :shape a keyword, the keys in their usual order, others kept"
  (fn []
    (assert/equal (sk/edn [{:text "a\"b" :at [1 2] :shape "rect" :size [3 4] :fill true :note {:by "me"}}])
                  "[{:shape :rect :at [1 2] :size [3 4] :text \"a\\\"b\" :fill true :note {:by \"me\"}}]")))

(test "drawn onto the SVG recorder at any scale, strokes never under a pixel"
  (fn []
    (let [r (svg/recorder measure)]
      (sk/draw! r [line {:shape "nope"}] {:x 5 :y 5 :k 0.1 :color "#123" :measure measure :pictures {}})
      (assert/equal (svg/markup r)
                    "<path d=\"M5 5L15 5\" fill=\"none\" stroke=\"#123\" stroke-width=\"1\" stroke-linejoin=\"round\" stroke-linecap=\"round\"/>"))
    (let [r (svg/recorder measure)]
      (sk/draw! r [{:shape "rect" :at [0 0] :size [100 50] :text "hi" :color "#f00"}]
                {:x 0 :y 0 :k 1 :color "#123" :measure measure :pictures {}})
      (assert/match (svg/markup r) (js/RegExp. "stroke=\"#f00\" stroke-width=\"2\""))
      (assert/match (svg/markup r) (js/RegExp. "<text x=\"50\" [^>]*>hi</text>")))))

(test "the text in a shape wraps to its width"
  (fn []
    ;; 14 px: 7 a glyph, 60 - 8 wide: 7 glyphs a line
    (assert/deepEqual (sk/text-lines {:shape "rect" :at [0 0] :size [60 50] :text "one two three"} measure)
                      ["one two" "three"])
    (assert/deepEqual (sk/text-lines {:shape "text" :at [0 0] :text "one two\nthree"} measure) ["one two" "three"])))
