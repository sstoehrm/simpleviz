(ns simpleviz.scene-test
  (:require ["node:test" :refer [test]]
            ["node:assert/strict$default" :as assert]
            [simpleviz.scene :as scene :refer [build-scene]]))

(def colors {:node {"svc" 120} :box {"zone" 1}})

(defn gnode [id type] {:id id :name id :type type :attrs {}})

(def graph
  {:nodes {"a" (gnode "a" "svc") "b" (gnode "b" "")}
   :edges [{:id "e0" :source "a" :target "b"
            :arrows {:source false :target true} :name "calls" :type "http"
            :attrs {:nodes ["a" "b"]}}]
   :boxes-by-name {"grp" {:id "b:grp" :name "grp" :type "" :components ["n:a"] :attrs {}}}})

(def layout
  {:width 500 :height 300
   :children [{:id "b:grp" :x 10 :y 20 :width 200 :height 150
               :children [{:id "n:a" :x 14 :y 40 :width 60 :height 30}]}
              {:id "n:b" :x 300 :y 50 :width 60 :height 30}]
   :edges [{:id "e0" :container "b:grp"
            :sections [{:startPoint {:x 1 :y 2} :bendPoints [{:x 3 :y 4}]
                        :endPoint {:x 5 :y 6}}
                       {:startPoint {:x 7 :y 8} :endPoint {:x 9 :y 10}}]
            :labels [{:x 2 :y 3 :width 40 :height 14 :text "calls (http)"}]}]})

(defn scene [] (build-scene {:layout layout :graph graph :colors colors}))

(defn items-of [kind] (filterv (fn [it] (= (:kind it) kind)) (:items (scene))))

(test "nodes get absolute positions and color slots"
  (fn []
    (let [[a] (filterv (fn [it] (= (:id it) "n:a")) (items-of "node"))
          [b] (filterv (fn [it] (= (:id it) "n:b")) (items-of "node"))]
      (assert/equal (:x a) 24)   ; 10 + 14
      (assert/equal (:y a) 60)   ; 20 + 40
      (assert/equal (:color-idx a) 120)
      (assert/equal (:x b) 300)
      (assert/ok (nil? (:color-idx b))))))

(test "boxes carry absolute rect, title-h, and no color slot when untyped"
  (fn []
    (let [[box] (items-of "box")]
      (assert/equal (:x box) 10)
      (assert/equal (:w box) 200)
      (assert/equal (:title-h box) 28)
      (assert/ok (nil? (:color-idx box))))))

(test "a typed box carries its type's color slot"
  (fn []
    (let [g (assoc-in graph [:boxes-by-name "grp" :type] "zone")
          [box] (filterv (fn [it] (= (:kind it) "box"))
                         (:items (build-scene {:layout layout :graph g :colors colors})))]
      (assert/equal (:color-idx box) 1)
      (assert/ok (nil? (:border box))))))

(test "edge sections are container-offset with pen-lifts preserved"
  (fn []
    (let [[e] (items-of "edge")]
      (assert/equal (.-length (:sections e)) 2)
      (assert/deepEqual (nth (:sections e) 0)
                        [{:x 11 :y 22} {:x 13 :y 24} {:x 15 :y 26}])
      (assert/deepEqual (nth (:sections e) 1)
                        [{:x 17 :y 28} {:x 19 :y 30}])
      (assert/equal (.-length (:points e)) 5)
      (assert/deepEqual (:arrows e) {:source false :target true})
      (assert/equal (:source e) "a")
      (assert/equal (:target e) "b"))))

(test "edge labels are container-offset"
  (fn []
    (let [[lbl] (items-of "edge-label")]
      (assert/equal (:x lbl) 12)   ; 2 + 10
      (assert/equal (:y lbl) 23)   ; 3 + 20
      (assert/equal (:text lbl) "calls (http)")
      (assert/equal (:edge-id lbl) "e0"))))

(test "draw order: boxes, edges, labels, nodes; scene carries size"
  (fn []
    (let [kinds (mapv (fn [it] (:kind it)) (:items (scene)))]
      (assert/deepEqual kinds ["box" "edge" "edge-label" "node" "node"])
      (assert/equal (:width (scene)) 500))))

(test "edges without sections or without graph entry are skipped"
  (fn []
    (let [l2 (assoc layout :edges [{:id "e0" :container "b:grp" :sections []}
                                   {:id "ghost" :sections [{:startPoint {:x 0 :y 0}
                                                            :endPoint {:x 1 :y 1}}]}])
          s (build-scene {:layout l2 :graph graph :colors colors})]
      (assert/deepEqual (filterv (fn [it] (= (:kind it) "edge")) (:items s)) []))))

(test "items carry padded bounding boxes"
  (fn []
    (let [[a] (filterv (fn [it] (= (:id it) "n:a")) (items-of "node"))
          [box] (items-of "box")
          [e] (items-of "edge")]
      ;; node n:a at 24,60 60x30, pad 10
      (assert/deepEqual (:bbox a) {:x0 14 :y0 50 :x1 94 :y1 100})
      (assert/deepEqual (:bbox box) {:x0 0 :y0 10 :x1 220 :y1 180})
      ;; edge points span 11..19 x 22..30, pad 10
      (assert/deepEqual (:bbox e) {:x0 1 :y0 12 :x1 29 :y1 40}))))

(test "visible? intersects bbox with a view rect"
  (fn []
    (let [it {:bbox {:x0 10 :y0 10 :x1 50 :y1 50}}]
      (assert/ok (scene/visible? it {:x0 0 :y0 0 :x1 20 :y1 20}))
      (assert/ok (scene/visible? it {:x0 49 :y0 49 :x1 100 :y1 100}))
      (assert/ok (not (scene/visible? it {:x0 51 :y0 0 :x1 100 :y1 100})))
      (assert/ok (not (scene/visible? it {:x0 0 :y0 51 :x1 100 :y1 100}))))))

(test "build-scene stays linear at 10k nodes + 10k edges (perf regression guard)"
  (fn []
    (let [n 10000
          idxs (js/Array.from (js/Array. n) (fn [_ i] i))
          nodes (js/Object.fromEntries
                 (.map idxs (fn [i] [(str "n" i)
                                     {:id (str "n" i) :name (str "n" i) :type "" :attrs {}}])))
          children (.map idxs
                         (fn [i] {:id (str "n:n" i) :x (* i 10) :y 0 :width 8 :height 8}))
          gedges (.map idxs
                       (fn [i] {:id (str "e" i) :source (str "n" i) :target (str "n" i)
                                :arrows {:source false :target true}
                                :name "" :type "" :attrs {}}))
          ledges (.map idxs
                       (fn [i] {:id (str "e" i)
                                :sections [{:startPoint {:x (* i 10) :y 4}
                                            :endPoint {:x (+ 8 (* i 10)) :y 4}}]}))
          layout {:width (* n 10) :height 100 :children children :edges ledges}
          g {:nodes nodes :edges gedges :boxes [] :boxes-by-name {} :parent-of {} :warnings []}
          t0 (js/performance.now)
          sc (build-scene {:layout layout :graph g :colors {:node {} :box {}}})
          elapsed (- (js/performance.now) t0)]
      (assert/equal (.-length (:items sc)) (* 2 n))
      (assert/ok (< elapsed 2000)
                 (str "build-scene took " (js/Math.round elapsed) "ms for 20k items")))))

(def diff-graph
  {:nodes {"a" (assoc (gnode "a" "svc") :diff "added")
           "b" (assoc (gnode "b" "") :diff "removed")}
   :edges [{:id "e0" :source "a" :target "b"
            :arrows {:source false :target true} :name "" :type ""
            :diff "modified" :changed {:direction {:old "->" :new "<->"}}
            :attrs {}}]
   :boxes-by-name {"grp" {:id "b:grp" :name "grp" :type "" :components ["n:a"]
                          :diff "modified" :diff-inside true :attrs {}}}})

(def diff-layout
  {:width 500 :height 300
   :children [{:id "b:grp" :x 10 :y 20 :width 200 :height 150
               :children [{:id "n:a" :x 14 :y 40 :width 60 :height 30}]}
              {:id "n:b" :x 300 :y 50 :width 60 :height 30}]
   :edges [{:id "e0" :container "root"
            :sections [{:startPoint {:x 1 :y 2} :endPoint {:x 5 :y 6}}]
            :labels [{:x 2 :y 3 :width 20 :height 14 :text "~"}]}]})

(test "diff status flows through to scene items"
  (fn []
    (let [sc (build-scene {:layout diff-layout :graph diff-graph :colors colors})
          by-id (reduce (fn [acc it] (assoc acc (:id it) it)) {} (:items sc))]
      (assert/equal (:diff (get by-id "n:a")) "added")
      (assert/equal (:diff (get by-id "n:b")) "removed")
      (assert/equal (:diff (get by-id "b:grp")) "modified")
      (assert/ok (:diff-inside (get by-id "b:grp")))
      (assert/equal (:diff (get by-id "e0")) "modified")
      (assert/ok (some? (:changed (get by-id "e0"))))
      (assert/equal (:diff (get by-id "e0-label")) "modified"))))

(test "diff-stops groups visible items by status"
  (fn []
    (let [items [{:kind "node" :id "n:a" :diff "added"}
                 {:kind "node" :id "n:b"}
                 {:kind "edge" :id "e0" :diff "removed"}
                 {:kind "edge-label" :id "e0-label" :diff "removed"}
                 {:kind "box" :id "b:x" :diff "modified"}]
          stops (scene/diff-stops {:items items})]
      (assert/deepEqual (mapv (fn [it] (:id it)) (get stops "added")) ["n:a"])
      (assert/deepEqual (mapv (fn [it] (:id it)) (get stops "modified")) ["b:x"])
      ;; edge labels are never stops
      (assert/deepEqual (mapv (fn [it] (:id it)) (get stops "removed")) ["e0"]))))

(test "diff-stops expands collapsed shells once per hidden status"
  (fn []
    (let [shell {:kind "box" :id "b:s" :diff "modified"
                 :collapsed true :diff-inside ["modified" "removed"]}
          stops (scene/diff-stops {:items [shell]})]
      ;; own :diff and hidden "modified" dedupe to ONE stop
      (assert/deepEqual (mapv (fn [it] (:id it)) (get stops "modified")) ["b:s"])
      (assert/deepEqual (mapv (fn [it] (:id it)) (get stops "removed")) ["b:s"])
      (assert/deepEqual (get stops "added") []))))

(test "diff-stops is nil-safe"
  (fn []
    (assert/deepEqual (get (scene/diff-stops nil) "added") [])))

(test "scene edges carry endpoint ids through"
  (fn []
    (let [g {:nodes {"a" (gnode "a" "")}
             :edges [{:id "e0" :source "a" :target "bx"
                      :source-id "n:a" :target-id "b:bx"
                      :arrows {:source false :target true}
                      :name "" :type "" :attrs {}}]
             :boxes-by-name {"bx" {:id "b:bx" :name "bx" :type "" :components [] :attrs {}}}}
          layout {:width 100 :height 100
                  :children [{:id "n:a" :x 0 :y 0 :width 60 :height 30}
                             {:id "b:bx" :x 70 :y 0 :width 30 :height 30}]
                  :edges [{:id "e0" :container "root"
                           :sections [{:startPoint {:x 0 :y 0} :endPoint {:x 1 :y 1}}]}]}
          sc (build-scene {:layout layout :graph g :colors colors})
          e (first (filterv (fn [it] (= (:kind it) "edge")) (:items sc)))]
      (assert/equal (:source-id e) "n:a")
      (assert/equal (:target-id e) "b:bx"))))

(test "empty boxes render as shells: collapsed style, flagged empty"
  (fn []
    (let [g {:nodes {} :edges []
             :boxes-by-name {"ghost" {:id "b:ghost" :name "ghost" :type ""
                                      :components [] :attrs {} :diff "removed"}}}
          l {:width 100 :height 60 :edges []
             :children [{:id "b:ghost" :x 10 :y 10 :width 80 :height 30}]}
          [box] (filterv (fn [it] (= (:kind it) "box"))
                         (:items (build-scene {:layout l :graph g :colors colors})))]
      (assert/equal (:collapsed box) true)
      (assert/equal (:empty box) true))))

(test "user-collapsed shells are not flagged empty"
  (fn []
    (let [g {:nodes {} :edges []
             :boxes-by-name {"grp2" {:id "b:grp2" :name "grp2" :type ""
                                     :components [] :attrs {} :collapsed true}}}
          l {:width 100 :height 60 :edges []
             :children [{:id "b:grp2" :x 10 :y 10 :width 80 :height 30}]}
          [box] (filterv (fn [it] (= (:kind it) "box"))
                         (:items (build-scene {:layout l :graph g :colors colors})))]
      (assert/equal (:collapsed box) true)
      (assert/ok (not (:empty box))))))

(test "box items display the label when present"
  (fn []
    (let [g {:nodes {} :edges []
             :boxes-by-name {"x" {:id "b:x" :name "x" :label "Fancy Label"
                                  :type "" :components ["n:a"] :attrs {}}}}
          l {:width 100 :height 60 :edges []
             :children [{:id "b:x" :x 10 :y 10 :width 80 :height 30}]}
          [box] (filterv (fn [it] (= (:kind it) "box"))
                         (:items (build-scene {:layout l :graph g :colors colors})))]
      (assert/equal (:name box) "Fancy Label"))))

(defn- node-with [attrs]
  (let [g (assoc-in graph [:nodes "b"] {:id "b" :name "b" :type "" :attrs attrs})
        sc (build-scene {:layout layout :graph g :colors colors})]
    (first (filterv (fn [it] (= (:id it) "n:b")) (:items sc)))))

(test "a node with a non-blank string :ref is flagged :ref?"
  (fn []
    (assert/equal (:ref? (node-with {:ref "sub/api.edn"})) true)
    (assert/equal (:ref? (node-with {:ref "  "})) false)
    (assert/equal (:ref? (node-with {:ref 3})) false)
    (assert/equal (:ref? (node-with {})) false)))

(test "a node with a non-blank string :md-ref is flagged :md-ref?"
  (fn []
    (assert/equal (:md-ref? (node-with {:md-ref "docs/spec.md"})) true)
    (assert/equal (:md-ref? (node-with {:md-ref "  "})) false)
    (assert/equal (:md-ref? (node-with {:md-ref 3})) false)
    (assert/equal (:md-ref? (node-with {:ref "sub/api.edn"})) false)))

(test "a node of type database is flagged :database?"
  (fn []
    (let [typed (fn [t attrs]
                  (let [g (assoc-in graph [:nodes "b"] {:id "b" :name "b" :type t :attrs attrs})
                        sc (build-scene {:layout layout :graph g :colors colors})]
                    (first (filterv (fn [it] (= (:id it) "n:b")) (:items sc)))))]
      (assert/equal (:database? (typed "database" {})) true)
      (assert/equal (:database? (typed "DataBase" {})) true)
      (assert/equal (:database? (typed "db" {})) false)
      (assert/equal (:database? (typed "" {})) false))))

(defn- box-with [attrs]
  (let [g (assoc-in graph [:boxes-by-name "grp" :attrs] attrs)
        sc (build-scene {:layout layout :graph g :colors colors})]
    (first (filterv (fn [it] (= (:id it) "b:grp")) (:items sc)))))

(test "a box with a non-blank string :md-ref is flagged :md-ref?"
  (fn []
    (assert/equal (:md-ref? (box-with {:md-ref "docs/spec.md"})) true)
    (assert/equal (:md-ref? (box-with {:md-ref ""})) false)
    (assert/equal (:md-ref? (box-with {})) false)))

(test "a node carries its :state only when it is a known one"
  (fn []
    (doseq [s ["new" "in-progress" "blocked" "done"]]
      (assert/equal (:state (node-with {:state s})) s))
    (assert/ok (nil? (:state (node-with {:state "paused"}))))
    (assert/ok (nil? (:state (node-with {:state 3}))))
    (assert/ok (nil? (:state (node-with {}))))))

(test "paired nodes and boxes are flagged, broken pairs too"
  (fn []
    (let [g (-> graph
                (assoc-in [:nodes "a" :pairs] [{:dir "out" :file "d.edn" :id "x" :kind "node"}])
                (assoc-in [:boxes-by-name "grp" :pairs] [{:dir "out" :file "d.edn" :id "y" :problem "no node or box y in d.edn"}]))
          items (:items (build-scene {:layout layout :graph g :colors colors}))
          by-id (fn [id] (some (fn [it] (when (= (:id it) id) it)) items))]
      (assert/equal (:pair? (by-id "n:a")) true)
      (assert/equal (:pair-problem? (by-id "n:a")) false)
      (assert/equal (:pair? (by-id "b:grp")) true)
      (assert/equal (:pair-problem? (by-id "b:grp")) true)
      (assert/equal (:pair? (by-id "n:b")) false)
      (assert/equal (.-length (:pairs (by-id "n:a"))) 1))))

(def ^:private m7 (fn [text _font] (* 7 (.-length text))))

(test "text-lines: line breaks, vectors, wrapping at TEXT-W"
  (fn []
    (assert/deepEqual (scene/text-lines "one\ntwo" m7) ["one" "two"])
    (assert/deepEqual (scene/text-lines ["a" "b\nc" 3] m7) ["a" "b" "c" "3"])
    (assert/deepEqual (scene/text-lines nil m7) [])
    (assert/deepEqual (scene/text-lines "   " m7) [])
    (assert/deepEqual (scene/text-lines {"a" 1} m7) [] "a map stays an attribute")
    ;; 7 px a char, 220 px wide: at most 31 chars a line, broken between words
    (let [lines (scene/text-lines "validates every incoming order and forwards it to billing" m7)]
      (assert/deepEqual lines ["validates every incoming order" "and forwards it to billing"])
      (assert/ok (every? (fn [l] (<= (m7 l nil) scene/TEXT-W)) lines)))
    ;; a word longer than a line keeps a line to itself
    (assert/deepEqual (scene/text-lines (str "a " (apply str (repeat 40 "x")) " b") m7)
                      ["a" (apply str (repeat 40 "x")) "b"])
    ;; a blank line inside the text stays
    (assert/deepEqual (scene/text-lines "a\n\nb" m7) ["a" "" "b"])))

(test "node and expanded box items carry their :text lines; the box's header grows"
  (fn []
    (let [n (node-with {:text "hello\nworld"})]
      (assert/deepEqual (:text-lines n) ["hello" "world"]))
    (let [b (box-with {:text "about this box"})]
      (assert/deepEqual (:text-lines b) ["about this box"])
      (assert/equal (:title-h b) (+ scene/TITLE-H (scene/text-height ["x"]))))))

(test ":highlight true marks nodes, boxes and edges; anything else doesn't"
  (fn []
    (let [g (-> graph
                (assoc-in [:nodes "a" :attrs] {:highlight true})
                (assoc-in [:nodes "b" :attrs] {:highlight "yes"})
                (assoc-in [:boxes-by-name "grp" :attrs] {:highlight true})
                (assoc :edges [(assoc-in (first (:edges graph)) [:attrs :highlight] true)]))
          sc (build-scene {:layout layout :graph g :colors colors})
          by-id (fn [id] (some (fn [it] (when (= (:id it) id) it)) (:items sc)))]
      (assert/equal (:highlight (by-id "n:a")) true)
      (assert/equal (:highlight (by-id "n:b")) false)
      (assert/equal (:highlight (by-id "b:grp")) true)
      (assert/equal (:highlight (by-id "e0")) true))))

(test "an edge's :text lines ride on its label and on the edge"
  (fn []
    (let [g (assoc-in graph [:edges 0 :attrs] {"text" "hello\nworld"})
          items (:items (build-scene {:layout layout :graph g :colors colors}))
          of (fn [kind] (some (fn [it] (when (= (:kind it) kind) it)) items))]
      (assert/deepEqual (:text-lines (of "edge-label")) ["hello" "world"])
      (assert/deepEqual (:text-lines (of "edge")) ["hello" "world"])
      (assert/deepEqual (:text-lines (first (items-of "edge-label"))) []))))

(test "a nameless edge label, sent to ELK as \" \", has no name line"
  (fn []
    (let [l (assoc-in layout [:edges 0 :labels 0 :text] " ")
          [lbl] (filterv (fn [it] (= (:kind it) "edge-label"))
                         (:items (build-scene {:layout l :graph graph :colors colors})))]
      (assert/equal (:text lbl) ""))))

(test "picture-size fits a picture into the room a node has for it, never larger than it is"
  (fn []
    (assert/deepEqual (scene/picture-size {:picture {:w 100 :h 50}}) {:w 100 :h 50})
    (assert/deepEqual (scene/picture-size {:picture {:w 440 :h 100}}) {:w 220 :h 50})
    (assert/deepEqual (scene/picture-size {:picture {:w 320 :h 640}}) {:w 80 :h 160})
    (assert/ok (nil? (scene/picture-size {:picture {:path "x.png"}})))
    (assert/ok (nil? (scene/picture-size {})))))

(test "a node item carries its picture as drawn, and says when its ref is a video"
  (fn []
    (let [item (fn [n] (first (:items (build-scene {:layout {:width 9 :height 9 :children [{:id "n:a" :x 0 :y 0 :width 9 :height 9}]}
                                                    :graph {:nodes {"a" (merge {:id "a" :name "a" :type "" :attrs {}} n)} :edges [] :boxes-by-name {}}
                                                    :colors {:node {} :box {}}}))))
          img {:src "data:x"}]
      (assert/deepEqual (:picture (item {:picture {:path "a.png" :w 440 :h 100 :img img}})) {:img img :w 220 :h 50})
      (assert/ok (nil? (:picture (item {}))))
      (assert/equal (:video? (item {:attrs {:ref "a.mp4"}})) true)
      (assert/equal (:video? (item {:attrs {:ref "a.edn"}})) false))))

(test "a node's sketch takes its :sketch-size, whatever it holds, instead of the picture"
  (fn []
    (assert/deepEqual (scene/picture-size {:attrs {:sketch [] :sketch-size [64 32]}}) {:w 64 :h 32})
    (assert/deepEqual (scene/picture-size {:attrs {:sketch []} :picture {:w 9 :h 9}}) {:w 240 :h 180})
    (assert/ok (nil? (scene/picture-size {:attrs {:sketch "see wiki"}})))
    (let [objs [{:shape "rect" :at [0 0] :size [1 1]}]
          n {:id "a" :name "a" :type "" :attrs {:sketch objs :sketch-size [64 32]} :pictures {"x.png" {:img "i"}}}
          sc (scene/build-scene {:layout {:children [{:id "n:a" :x 0 :y 0 :width 88 :height 70}]}
                                 :graph {:nodes {:a n} :edges [] :boxes-by-name {}}
                                 :colors {:node {} :box {}}})
          it (first (:items sc))]
      (assert/deepEqual (:sketch it) {:objs objs :w 64 :h 32 :pictures {"x.png" {:img "i"}}})
      (assert/ok (nil? (:picture it))))))
