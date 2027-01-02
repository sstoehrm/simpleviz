(ns sketch
  "The :sketch of a node: a vector of objects, back to front, drawn on a
  page of :sketch-size's proportions, its longer side PAGE units. What
  counts as a size and as an object, shared by the server, which warns,
  and the page, which draws (squint compiles it)."
  (:require [clojure.string :as str]
            [paths]))

(def PAGE 400)

(def DEFAULT-SIZE [240 180])

;; the shortest and longest side a :sketch-size may have, pixels
(def MIN-PIXELS 8)
(def MAX-PIXELS 1920)

;; what the page's size selector offers, pixels
(def SQUARES [[16 16] [32 32] [64 64] [128 128] [256 256] [512 512] [768 768]])
(def RECTANGLES [[128 64] [160 120] [240 180] [320 180] [400 300] [640 480] [1024 768] [1366 768]
                 [180 240] [768 1024]
                 ;; 9:16, a phone
                 [180 320] [360 640] [768 1366]])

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

(defn size
  "The [width height] in pixels the sketch in `attrs` shows at."
  [attrs]
  (let [v (:sketch-size attrs)] (if (size? v) v DEFAULT-SIZE)))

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
