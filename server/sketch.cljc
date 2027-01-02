(ns sketch
  "The :sketch of a node: a vector of objects, back to front, drawn on a
  page of its :sketch-ratio, its longer side PAGE units. What
  counts as a size and as an object, shared by the server, which warns,
  and the page, which draws (squint compiles it)."
  (:require [clojure.string :as str]
            [paths]))

(def PAGE 400)

;; the proportions the page offers, [width height]
(def RATIOS [[1 1] [4 3] [16 9] [3 4] [9 16]])
(def DEFAULT-RATIO [4 3])

;; :sketch-scale: how large a node shows its sketch, the longer side in
;; the graph's units
(def SCALES [["small" 120] ["medium" 240] ["large" 640] ["huge" 1366]])
(def DEFAULT-SCALE "medium")

;; the longer side of the .png a sketch with a ratio or scale syncs to
(def FILE-PIXELS 1920)

(def DEFAULT-SIZE [240 180])

;; the shortest and longest side a :sketch-size may have, pixels
(def MIN-PIXELS 8)
(def MAX-PIXELS 1920)

(def SHAPES ["rect" "ellipse" "line" "arrow" "text" "pen" "image"])

(defn objects
  "The objects in attributes `attrs`, nil without a sketch: any other
  :sketch value is an ordinary attribute."
  [attrs]
  (let [v (:sketch attrs)]
    (when (vector? v) v)))

(defn size?
  "Is v a :sketch-size, [width height] in whole pixels?"
  [v]
  (and (vector? v) (= 2 (count v))
       (every? (fn [n] (and (number? n) (<= MIN-PIXELS n MAX-PIXELS) (zero? (mod n 1)))) v)))

(defn ratio?
  "Is v a :sketch-ratio, [width height] in whole numbers, neither side
  over ten times the other?"
  [v]
  (and (vector? v) (= 2 (count v))
       (every? (fn [n] (and (number? n) (<= 1 n 100) (zero? (mod n 1)))) v)
       (<= (apply max v) (* 10 (apply min v)))))

(defn- scale-side
  "The longer side a :sketch-scale v stands for, nil for anything else."
  [v]
  (let [s #?(:clj (if (keyword? v) (name v) v) :default v)]
    (some (fn [[n side]] (when (= n s) side)) SCALES)))

(defn scale? [v] (some? (scale-side v)))

(defn- whole [n] #?(:clj (Math/round (double n)) :default (js/Math.round n)))

(defn- sized
  "[width height] of `ratio`, the longer side `side`."
  [[w h] side]
  (let [k (/ side (max w h))] [(whole (* k w)) (whole (* k h))]))

(defn ratio
  "The [width height] proportions of the sketch in `attrs`: of a
  :sketch-size the one offered that is as good as it, else its own."
  [attrs]
  (let [v (:sketch-size attrs)]
    (cond
      (size? v) (let [[w h] v
                      near? (fn [[rw rh]] (< (abs (- (/ (* w rh) (* h rw)) 1)) 0.01))]
                  (or (some (fn [r] (when (near? r) r)) RATIOS)
                      (let [g (loop [a w b h] (if (zero? b) a (recur b (mod a b))))]
                        [(/ w g) (/ h g)])))
      (ratio? (:sketch-ratio attrs)) (:sketch-ratio attrs)
      :else DEFAULT-RATIO)))

(defn scale
  "The name of the scale the sketch in `attrs` shows at, nil when its
  :sketch-size says it in pixels."
  [attrs]
  (when-not (size? (:sketch-size attrs))
    (let [v (:sketch-scale attrs)
          side (or (scale-side v) (scale-side DEFAULT-SCALE))]
      (some (fn [[n s]] (when (= s side) n)) SCALES))))

(defn nearest-scale
  "The name of the scale closest to [w h] pixels."
  [[w h]]
  (let [side (max w h)
        off (fn [[_ s]] (/ (max s side) (min s side)))]
    (first (reduce (fn [a b] (if (< (off b) (off a)) b a)) SCALES))))

(defn size
  "The [width height] the sketch in `attrs` shows at: its :sketch-size,
  else its :sketch-ratio at its :sketch-scale."
  [attrs]
  (let [v (:sketch-size attrs)]
    (if (size? v) v (sized (ratio attrs) (scale-side (scale attrs))))))

(defn file-size
  "The [width height] in pixels of the file the sketch in `attrs` syncs
  to. One with neither ratio nor scale keeps the size it shows at, so
  files written before there were any stay as they are."
  [attrs]
  (if (and (not (size? (:sketch-size attrs)))
           (or (ratio? (:sketch-ratio attrs)) (scale? (:sketch-scale attrs))))
    (sized (ratio attrs) FILE-PIXELS)
    (size attrs)))

(defn page
  "The [width height] of the page, in its units, of a sketch shown at
  [w h] pixels."
  [[w h]]
  (let [k (/ PAGE (max w h))] [(* w k) (* h k)]))

(defn shape
  "Object o's shape as a string."
  [o]
  (let [s (:shape o)] #?(:clj (if (keyword? s) (name s) s) :default s)))

(defn- point? [v]
  (and (vector? v) (= 2 (count v)) (every? (fn [n] (and (number? n) (<= -100000 n 100000))) v)))

(defn- extent? [v] (and (point? v) (every? pos? v)))

(defn- text? [v] (and (string? v) (not (str/blank? v))))

(defn problem
  "Why object o can't be drawn, nil when it can."
  [o]
  (if-not (map? o)
    "must be a map"
    (let [s (shape o)
          point (fn [k] (when-not (point? (get o k)) (str k " must be a point [x y]")))
          extent (fn [] (when-not (extent? (:size o)) ":size must be [width height], above 0"))]
      (case s
        ("rect" "ellipse") (or (point :at) (extent))
        "image" (or (point :at) (extent)
                    (when-not (and (string? (:src o)) (paths/picture-path? (str/trim (:src o))))
                      ":src must name a picture file"))
        "text" (or (point :at) (when-not (text? (:text o)) ":text must be a text"))
        ("line" "arrow") (or (point :from) (point :to))
        "pen" (when-not (and (vector? (:points o)) (> (count (:points o)) 1) (every? point? (:points o)))
                ":points must be two or more points [x y]")
        (str ":shape must be one of " (str/join ", " (map (fn [n] (str ":" n)) SHAPES)))))))

(defn sync-path?
  "Is v a :sync, the .png or .svg file a sketch is written to?"
  [v]
  (and (string? v) (some? (re-find #"(?i)\.(png|svg)$" (str/trim v)))))

(defn picture-values
  "The picture files the sketch in `attrs` shows, as written, distinct."
  [attrs]
  (vec (distinct (map (fn [o] (str/trim (:src o)))
                      (filter (fn [o] (and (nil? (problem o)) (= "image" (shape o))))
                              (or (objects attrs) []))))))
