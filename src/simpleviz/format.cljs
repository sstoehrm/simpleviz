(ns simpleviz.format
  (:require [sketch]))

;; Inspector attribute value -> hiccup (issue #32). Strings stay plain;
;; vectors become bullet lists; maps become lists enumerated by their
;; keys; scalars stringify; nesting recurses. Pure — no DOM — so the
;; node tests can cover it.

(defn basename [p]
  (let [i (.lastIndexOf p "/")]
    (if (neg? i) p (.slice p (inc i)))))

(defn tab-title
  "Browser tab title for the loaded graph: the served file's name, in
  compare mode \"old → new\" (basenames), plain \"simpleviz\" before a
  graph is loaded."
  [g]
  (cond
    (some? (:compare g)) (str (basename (:old (:compare g))) " → "
                              (basename (:new (:compare g))) " — simpleviz")
    (some? (:file g)) (str (:file g) " — simpleviz")
    :else "simpleviz"))

(defn value->hiccup [v]
  (cond
    (string? v) v
    (nil? v) "—"
    (vector? v) (into [:ul {:class "dd-list"}]
                      (map-indexed
                       (fn [i x] [:li {:key (str i)} (value->hiccup x)])
                       v))
    (map? v) (into [:ol {:class "dd-map"}]
                   (map (fn [[k x]]
                          [:li {:key k}
                           [:span {:class "dd-map-key"} (str k ":")] " "
                           (value->hiccup x)])
                        (js/Object.entries v)))
    :else (str v)))

;; attrs already represented visually (endpoints/arrow on the canvas,
;; membership by containment, a hand-placed element's :pos and an
;; edge's :ends by where they are) stay out of the inspector and the
;; tooltip
(def ^:private hidden-attrs
  {"edge" #{"nodes" "direction" "ends"}
   "node" #{"pos"}
   "box" #{"components" "pos"}})

(defn visible-attrs
  "The [key value] attr pairs to show for a selection or scene item —
  anything with :kind and :attrs."
  [sel]
  (let [hidden (get hidden-attrs (:kind sel))]
    (filterv (fn [[k _]] (not (or (and (some? hidden) (.has hidden k))
                                  ;; drawn in the node, opened in the sketch editor
                                  (and (= k "sketch") (some? (sketch/objects (:attrs sel)))))))
             (js/Object.entries (or (:attrs sel) {})))))
