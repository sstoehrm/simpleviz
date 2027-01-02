(ns simpleviz.sketch
  (:require [sketch :as fmt]
            [simpleviz.editor :refer [edn-text]]))

;; The objects of a node's :sketch (sketch.cljc): how they draw and what
;; moving, resizing and drawing them does. Everything is in the page's
;; units; draw! scales. No DOM — the painter's context comes as an
;; argument, so the SVG recorder and node tests take it too.

(def FONT-SIZE 14)
(def ^:private LINE 1.25)
(def ^:private PAD 4)
(def ^:private STROKE 2)
;; the least a side can be resized to
(def ^:private MIN-SIDE 4)

(defn font-size [o]
  (let [v (:font-size o)] (if (and (number? v) (pos? v)) v FONT-SIZE)))

(defn- font [px] (str px "px system-ui, sans-serif"))

(defn- wrap [line max-w width]
  (let [words (filterv (fn [w] (not= w "")) (.split line " "))]
    (if (empty? words)
      [""]
      (loop [ws (rest words) cur (first words) acc []]
        (if (empty? ws)
          (conj acc cur)
          (let [cand (str cur " " (first ws))]
            (if (<= (width cand) max-w)
              (recur (rest ws) cand acc)
              (recur (rest ws) (first ws) (conj acc cur)))))))))

(defn text-lines
  "The lines object o's :text shows as: split at line breaks, in a
  rectangle or ellipse also wrapped to its width. Measured at the
  page's scale, so every size of the sketch breaks them alike."
  [o measure]
  (let [t (:text o)]
    (if (or (not (string? t)) (= "" (.trim t)))
      []
      (let [width (fn [s] (measure s (font (font-size o))))
            lines (.split t "\n")]
        (if (= "text" (:shape o))
          (vec lines)
          (vec (mapcat (fn [l] (wrap l (- (nth (:size o) 0) (* 2 PAD)) width)) lines)))))))

(defn bounds
  "The box {:x :y :w :h} around object o."
  [o measure]
  (case (:shape o)
    "text" (let [fs (font-size o)
                 lines (text-lines o measure)]
             {:x (nth (:at o) 0) :y (nth (:at o) 1)
              :w (reduce (fn [m l] (js/Math.max m (measure l (font fs)))) 0 lines)
              :h (* LINE fs (count lines))})
    ("line" "arrow" "pen")
    (let [pts (if (= "pen" (:shape o)) (:points o) [(:from o) (:to o)])
          xs (mapv first pts)
          ys (mapv second pts)
          x (apply js/Math.min xs)
          y (apply js/Math.min ys)]
      {:x x :y y :w (- (apply js/Math.max xs) x) :h (- (apply js/Math.max ys) y)})
    {:x (nth (:at o) 0) :y (nth (:at o) 1) :w (nth (:size o) 0) :h (nth (:size o) 1)}))

(defn- segment-distance [x y [ax ay] [bx by]]
  (let [dx (- bx ax) dy (- by ay)
        len2 (+ (* dx dx) (* dy dy))
        t (if (zero? len2) 0 (js/Math.max 0 (js/Math.min 1 (/ (+ (* (- x ax) dx) (* (- y ay) dy)) len2))))]
    (js/Math.hypot (- x (+ ax (* t dx))) (- y (+ ay (* t dy))))))

(defn- near-path? [pts x y tol]
  (boolean (some (fn [i] (<= (segment-distance x y (nth pts (dec i)) (nth pts i)) tol))
                 (range 1 (count pts)))))

(defn- on? [o x y tol measure]
  (case (:shape o)
    ("line" "arrow") (near-path? [(:from o) (:to o)] x y tol)
    "pen" (near-path? (:points o) x y tol)
    (let [{bx :x by :y :keys [w h]} (bounds o measure)]
      (if (= "ellipse" (:shape o))
        (let [nx (/ (- x bx (/ w 2)) (/ w 2)) ny (/ (- y by (/ h 2)) (/ h 2))]
          (<= (+ (* nx nx) (* ny ny)) 1))
        (and (<= bx x (+ bx w)) (<= by y (+ by h)))))))

(defn hit
  "The index of the topmost object at x, y — lines within `tol` — or nil."
  [objs x y tol measure]
  (loop [i (dec (count objs))]
    (cond (neg? i) nil
          (and (nil? (fmt/problem (nth objs i))) (on? (nth objs i) x y tol measure)) i
          :else (recur (dec i)))))

(defn- whole [n] (js/Math.round n))
(defn- tenth [n] (/ (js/Math.round (* 10 n)) 10))

(defn in-area
  "The indexes of the objects wholly inside the rectangle between corners
  [x0 y0] and [x1 y1]."
  [objs [x0 y0] [x1 y1] measure]
  (let [l (js/Math.min x0 x1) r (js/Math.max x0 x1)
        t (js/Math.min y0 y1) b (js/Math.max y0 y1)]
    (filterv (fn [i]
               (let [o (nth objs i)]
                 (when (nil? (fmt/problem o))
                   (let [{:keys [x y w h]} (bounds o measure)]
                     (and (<= l x) (<= (+ x w) r) (<= t y) (<= (+ y h) b))))))
             (range (count objs)))))

(defn- shift [o dx dy]
  (let [by (fn [[px py]] [(tenth (+ px dx)) (tenth (+ py dy))])]
    (case (:shape o)
      ("line" "arrow") (assoc o :from (by (:from o)) :to (by (:to o)))
      "pen" (assoc o :points (mapv by (:points o)))
      (assoc o :at (by (:at o))))))

(defn move
  "Objects `os` moved together by dx, dy; the middle of each stays on the
  page [pw ph], so none can get lost."
  [os dx dy [pw ph] measure]
  (let [bs (mapv (fn [o] (bounds o measure)) os)
        within (fn [d mids size]
                 (let [lo (- (apply js/Math.min mids))
                       hi (- size (apply js/Math.max mids))]
                   ;; further apart than the page is wide: they stay
                   (if (> lo hi) 0 (whole (js/Math.max lo (js/Math.min hi d))))))
        dx (within dx (mapv (fn [{:keys [x w]}] (+ x (/ w 2))) bs) pw)
        dy (within dy (mapv (fn [{:keys [y h]}] (+ y (/ h 2))) bs) ph)]
    (mapv (fn [o] (shift o dx dy)) os)))

(defn handles
  "The points [{:id :x :y}] object o is resized by."
  [o measure]
  (let [{:keys [x y w h]} (bounds o measure)]
    (case (:shape o)
      ("line" "arrow") [{:id "from" :x (nth (:from o) 0) :y (nth (:from o) 1)}
                        {:id "to" :x (nth (:to o) 0) :y (nth (:to o) 1)}]
      "pen" []
      "text" [{:id "se" :x (+ x w) :y (+ y h)}]
      [{:id "nw" :x x :y y} {:id "ne" :x (+ x w) :y y}
       {:id "sw" :x x :y (+ y h)} {:id "se" :x (+ x w) :y (+ y h)}])))

(defn resize
  "Object o with its handle `id` dragged to x, y; with `keep?` a
  rectangle's, ellipse's or picture's proportions stay."
  [o id x y keep? measure]
  (case (:shape o)
    ("line" "arrow") (assoc o id [(whole x) (whole y)])
    "pen" o
    "text" (let [n (js/Math.max 1 (count (text-lines o measure)))]
             (assoc o :font-size (js/Math.max 6 (js/Math.min 300 (whole (/ (- y (nth (:at o) 1)) (* LINE n)))))))
    (let [[ax ay] (:at o)
          [w h] (:size o)
          west? (.includes id "w")
          north? (.includes id "n")
          ;; the corner across stays
          fx (if west? (+ ax w) ax)
          fy (if north? (+ ay h) ay)
          nw (js/Math.max MIN-SIDE (if west? (- fx x) (- x fx)))
          nh (js/Math.max MIN-SIDE (if north? (- fy y) (- y fy)))
          k (js/Math.max (/ nw w) (/ nh h))
          nw (whole (if keep? (* w k) nw))
          nh (whole (if keep? (* h k) nh))]
      (assoc o
             :at [(whole (if west? (- fx nw) fx)) (whole (if north? (- fy nh) fy))]
             :size [nw nh]))))

(defn frame
  "The box {:x :y :w :h} around all of `os`."
  [os measure]
  (let [bs (mapv (fn [o] (bounds o measure)) os)
        x (apply js/Math.min (mapv :x bs))
        y (apply js/Math.min (mapv :y bs))]
    {:x x :y y
     :w (- (apply js/Math.max (mapv (fn [b] (+ (:x b) (:w b))) bs)) x)
     :h (- (apply js/Math.max (mapv (fn [b] (+ (:y b) (:h b))) bs)) y)}))

(defn frame-handles
  "The corners several objects `os` are resized by together."
  [os measure]
  (let [{:keys [x y w h]} (frame os measure)]
    [{:id "nw" :x x :y y} {:id "ne" :x (+ x w) :y y}
     {:id "sw" :x x :y (+ y h)} {:id "se" :x (+ x w) :y (+ y h)}]))

(defn resize-all
  "Objects `os` resized together, the corner `id` of their frame dragged
  to x, y and the one across staying. Their proportions stay with
  `keep?`, and always with a picture among them. A label's font grows
  with the smaller of the two directions, so it keeps its room."
  [os id x y keep? measure]
  (let [{fx :x fy :y :keys [w h]} (frame os measure)
        west? (.includes id "w")
        north? (.includes id "n")
        ;; the corner across
        cx (if west? (+ fx w) fx)
        cy (if north? (+ fy h) fy)
        factor (fn [d side] (if (pos? side) (/ (js/Math.max MIN-SIDE d) side) nil))
        kx (factor (if west? (- cx x) (- x cx)) w)
        ky (factor (if north? (- cy y) (- y cy)) h)
        keep? (or keep? (some (fn [o] (= "image" (:shape o))) os))
        k (js/Math.max (or kx 0) (or ky 0))
        ;; a frame without width or height keeps none
        kx (cond (nil? kx) 1 keep? k :else kx)
        ky (cond (nil? ky) 1 keep? k :else ky)
        at (fn [[px py]] [(tenth (+ cx (* kx (- px cx)))) (tenth (+ cy (* ky (- py cy))))])]
    (mapv (fn [o]
            (case (:shape o)
              ("line" "arrow") (assoc o :from (at (:from o)) :to (at (:to o)))
              "pen" (assoc o :points (mapv at (:points o)))
              "text" (assoc o :at (at (:at o))
                            :font-size (js/Math.max 6 (js/Math.min 300 (tenth (* (js/Math.min kx ky) (font-size o))))))
              (let [[sw sh] (:size o)]
                (assoc o :at (at (:at o))
                       :size [(js/Math.max 1 (tenth (* kx sw))) (js/Math.max 1 (tenth (* ky sh)))]))))
          os)))

(defn- thin
  "Points `pts` without those closer than `tol` to the line their
  neighbours draw (Ramer-Douglas-Peucker)."
  [pts tol]
  (if (< (count pts) 3)
    pts
    (let [a (first pts)
          b (peek pts)
          dist (fn [i] (segment-distance (nth (nth pts i) 0) (nth (nth pts i) 1) a b))
          far (reduce (fn [m i] (if (> (dist i) (dist m)) i m)) 1 (range 1 (dec (count pts))))]
      (if (<= (dist far) tol)
        [a b]
        (into (thin (vec (.slice pts 0 (inc far))) tol)
              (rest (thin (vec (.slice pts far)) tol)))))))

(defn drawn
  "The object that dragging with tool `tool` along points `pts` makes on
  page [pw ph]: a rectangle or ellipse of the usual size for a click,
  nil for a line or stroke too short to see."
  [tool pts [pw ph]]
  (let [[x0 y0] (first pts)
        [x1 y1] (peek pts)
        far? (> (js/Math.hypot (- x1 x0) (- y1 y0)) 3)]
    (case tool
      ("rect" "ellipse")
      (if far?
        {:shape tool :at [(whole (js/Math.min x0 x1)) (whole (js/Math.min y0 y1))]
         :size [(js/Math.max MIN-SIDE (whole (js/Math.abs (- x1 x0)))) (js/Math.max MIN-SIDE (whole (js/Math.abs (- y1 y0))))]}
        (let [w (js/Math.min 100 pw) h (js/Math.min 60 ph)]
          {:shape tool :at [(whole (- x0 (/ w 2))) (whole (- y0 (/ h 2)))] :size [(whole w) (whole h)]}))
      ("line" "arrow")
      (when far? {:shape tool :from [(whole x0) (whole y0)] :to [(whole x1) (whole y1)]})
      "pen"
      (let [pts (mapv (fn [[x y]] [(tenth x) (tenth y)]) (thin (vec pts) 0.5))
            ps (reduce (fn [len i] (+ len (js/Math.hypot (- (nth (nth pts i) 0) (nth (nth pts (dec i)) 0))
                                                         (- (nth (nth pts i) 1) (nth (nth pts (dec i)) 1)))))
                       0 (range 1 (count pts)))]
        (when (> ps 1) {:shape "pen" :points pts}))
      nil)))

;; --- the part shown --------------------------------------------------------

(def ^:private MAX-ZOOM 16)

(defn panned
  "The part `area` {:x :y :w :h} of the whole `base` moved to x, y, kept
  inside it."
  [area base x y]
  (let [within (fn [v lo size part] (js/Math.max lo (js/Math.min v (- (+ lo size) part))))]
    (assoc area
           :x (within x (:x base) (:w base) (:w area))
           :y (within y (:y base) (:h base) (:h area)))))

(defn zoomed
  "The part of `base` shown after zooming `area` by `factor` (above 1:
  in), the point x, y staying where it is; nil when that is all of it."
  [area base x y factor]
  (let [w (js/Math.max (/ (:w base) MAX-ZOOM) (/ (:w area) factor))
        k (/ w (:w area))]
    (when (< w (* 0.999 (:w base)))
      (panned {:w w :h (* k (:h area))} base
              (- x (* k (- x (:x area)))) (- y (* k (- y (:y area))))))))

;; `is`: indexes, ascending; the objects there keep their order
(defn picked [objs is] (mapv (fn [i] (nth objs i)) is))
(defn without [objs is] (vec (.filter objs (fn [_ i] (not (.includes is i))))))
(defn to-front [objs is] (into (without objs is) (picked objs is)))
(defn to-back [objs is] (into (picked objs is) (without objs is)))
(defn replaced
  "`objs` with `os` in the places `is`."
  [objs is os]
  (vec (.map objs (fn [o i] (let [k (.indexOf is i)] (if (neg? k) o (nth os k)))))))

(def ^:private KEYS ["shape" "at" "size" "from" "to" "points" "src" "text" "font-size" "color" "fill"])

(defn edn
  "`objs` as the EDN text of a :sketch."
  [objs]
  (let [one (fn [o]
              (if-not (map? o)
                (edn-text o)
                (let [ks (into (filterv (fn [k] (some? (get o k))) KEYS)
                               (filterv (fn [k] (not (.includes KEYS k))) (js/Object.keys o)))]
                  (str "{" (.join (mapv (fn [k] (str ":" k " " (if (= k "shape") (str ":" (get o k)) (edn-text (get o k))))) ks) " ") "}"))))]
    (str "[" (.join (mapv one objs) " ") "]")))

;; --- drawing --------------------------------------------------------------

(defn- path! [ctx pts x y k]
  (.beginPath ctx)
  (doseq [[i [px py]] (map-indexed (fn [i p] [i p]) pts)]
    (if (zero? i)
      (.moveTo ctx (+ x (* k px)) (+ y (* k py)))
      (.lineTo ctx (+ x (* k px)) (+ y (* k py))))))

;; a polyline: the SVG recorder has no ellipse
(defn- ellipse-points [[x y] [w h]]
  (mapv (fn [i]
          (let [a (/ (* i 2 js/Math.PI) 64)]
            [(+ x (* (/ w 2) (inc (js/Math.cos a)))) (+ y (* (/ h 2) (inc (js/Math.sin a))))]))
        (range 64)))

(defn- draw-text! [ctx o {:keys [x y k measure]}]
  (let [lines (text-lines o measure)
        fs (font-size o)
        step (* LINE fs)
        free? (= "text" (:shape o))
        {bx :x by :y :keys [w h]} (bounds o measure)
        top (if free? by (+ by (/ (- h (* step (count lines))) 2)))
        tx (if free? bx (+ bx (/ w 2)))]
    (set! (.-textAlign ctx) (if free? "left" "center"))
    (set! (.-font ctx) (font (* k fs)))
    (doseq [[i l] (map-indexed (fn [i l] [i l]) lines)]
      ;; the baseline, for glyphs centred in their line
      (.fillText ctx l (+ x (* k tx)) (+ y (* k (+ top (* step i) (* 0.97 fs))))))))

(defn- draw-arrow! [ctx o lw {:keys [x y k]}]
  (let [[ax ay] (:from o)
        [bx by] (:to o)
        len (js/Math.hypot (- bx ax) (- by ay))]
    (when (pos? len)
      (let [ux (/ (- bx ax) len) uy (/ (- by ay) len)
            size (js/Math.min len (js/Math.max 12 (/ (* 4 lw) k)))
            half (* 0.4 size)
            ;; the line ends inside its head, or it would blunt the tip
            mx (- bx (* ux size)) my (- by (* uy size))]
        (path! ctx [(:from o) [(+ mx (* ux size 0.3)) (+ my (* uy size 0.3))]] x y k)
        (.stroke ctx)
        (path! ctx [[bx by] [(- mx (* uy half)) (+ my (* ux half))] [(+ mx (* uy half)) (- my (* ux half))]] x y k)
        (.closePath ctx)
        (.fill ctx)))))

(defn draw!
  "Draw `objs`, back to front, onto ctx with the page's corner at x, y
  and k pixels a unit. `color` is that of an object without its own;
  `pictures` maps a :src to {:img}, one that isn't there leaves a
  dashed frame. A stroke is never thinner than `min-stroke` pixels
  (1), so a small sketch keeps its lines. Objects that can't be drawn
  are left out."
  [ctx objs {:keys [x y k color pictures min-stroke] :as opts}]
  (let [lw (js/Math.max (or min-stroke 1) (* STROKE k))
        a0 (.-globalAlpha ctx)]
    (set! (.-lineJoin ctx) "round")
    (set! (.-lineCap ctx) "round")
    (doseq [o objs]
      (when (nil? (fmt/problem o))
        ;; first the default: a canvas ignores a color it can't read
        (doseq [c [color (:color o)]]
          (when (string? c)
            (set! (.-strokeStyle ctx) c)
            (set! (.-fillStyle ctx) c)))
        (set! (.-lineWidth ctx) lw)
        (case (:shape o)
          ("rect" "ellipse")
          (let [[ox oy] (:at o)
                [w h] (:size o)]
            (path! ctx (if (= "rect" (:shape o))
                         [[ox oy] [(+ ox w) oy] [(+ ox w) (+ oy h)] [ox (+ oy h)]]
                         (ellipse-points (:at o) (:size o)))
                   x y k)
            (.closePath ctx)
            (when (true? (:fill o))
              (set! (.-globalAlpha ctx) (* a0 0.2))
              (.fill ctx)
              (set! (.-globalAlpha ctx) a0))
            (.stroke ctx)
            (draw-text! ctx o opts))
          "line" (do (path! ctx [(:from o) (:to o)] x y k) (.stroke ctx))
          "arrow" (draw-arrow! ctx o lw opts)
          "pen" (do (path! ctx (:points o) x y k) (.stroke ctx))
          "text" (draw-text! ctx o opts)
          "image"
          (let [[ox oy] (:at o)
                [w h] (:size o)
                img (:img (get pictures (.trim (:src o))))]
            (if (some? img)
              (do (set! (.-imageSmoothingQuality ctx) "high")
                  (.drawImage ctx img (+ x (* k ox)) (+ y (* k oy)) (* k w) (* k h)))
              (do (path! ctx [[ox oy] [(+ ox w) oy] [(+ ox w) (+ oy h)] [ox (+ oy h)]] x y k)
                  (.closePath ctx)
                  (.setLineDash ctx [4 3])
                  (.stroke ctx)
                  (.setLineDash ctx [])))))))
    (set! (.-lineJoin ctx) "miter")
    (set! (.-lineCap ctx) "butt")))
