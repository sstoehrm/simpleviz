(ns simpleviz.manual
  "Manual layout: nodes and boxes where their :pos [col row] puts them,
  on a grid of GRID px — top-level ones on the canvas, nested ones inside
  their box. A box none of whose contents has a :pos keeps its layered
  inside; one with them grows or shrinks to what it holds. Placing moves
  each element, its contents with it, and routes the edges between
  elements that moved apart: level or plumb through what their ends
  share, else bent once at a right angle. Pure."
  (:require [simpleviz.editor :refer [top-box-of]]))

(def GRID 20)

;; cell [0 0]'s top-left: room for what sticks out of an element there —
;; a self-loop and its label above it
(def ^:private MARGIN (* 2 GRID))

(def ROOT-ORIGIN
  "Where cell [0 0] of the canvas starts: room for what sticks out of an
  element there — a self-loop and its label above it."
  {:x MARGIN :y MARGIN})

(defn cell->xy
  "The top-left of cell [col row] counted from `origin` (the canvas's
  by default)."
  ([cell] (cell->xy cell ROOT-ORIGIN))
  ([[col row] origin]
   {:x (+ (:x origin) (* col GRID)) :y (+ (:y origin) (* row GRID))}))

(defn xy->cell
  "The cell, counted from `origin` (the canvas's by default), whose
  top-left is nearest x y — never left of or above cell 0."
  ([x y] (xy->cell x y ROOT-ORIGIN))
  ([x y origin]
   ;; Math.max, not max: rounding -0.3 gives -0, which max keeps
   [(js/Math.max 0 (js/Math.round (/ (- x (:x origin)) GRID)))
    (js/Math.max 0 (js/Math.round (/ (- y (:y origin)) GRID)))]))

(defn- up-to-grid [v] (* GRID (js/Math.ceil (/ v GRID))))

;; a box's padding when its layout doesn't carry one (transform/to-elk
;; puts :pad on every box with contents)
(def ^:private DEFAULT-PAD {:top 40 :left 14 :bottom 14 :right 14})

(defn- inner-origin
  "Where cell [0 0] inside box `b` starts, relative to the box: past its
  padding, rounded up to the grid — on a box on a cell, the canvas's grid."
  [b]
  (let [pad (or (:pad b) DEFAULT-PAD)]
    {:x (up-to-grid (:left pad)) :y (up-to-grid (:top pad))}))

;; the gap above the row of elements that have no :pos yet
(def ^:private STRIP-GAP 40)

(defn- top-id
  "The elk id of the top-level element holding elk id `id`, or `id`."
  [parent-of id]
  (if-let [b (top-box-of parent-of id)] (str "b:" b) id))

(defn- pos-of
  "The [col row] of elk id `id` in graph g, or nil."
  [g id]
  (if (.startsWith id "n:")
    (:pos (get (:nodes g) (.slice id 2)))
    (:pos (get (:boxes-by-name g) (.slice id 2)))))

(defn manual?
  "Is graph g laid out by hand: has a top-level node or box a :pos? (The
  server keeps a nested :pos only when its boxes, up to the top level,
  have one too.) In a comparison, a removed element's :pos is the old
  file's and doesn't count."
  [g]
  (let [placed? (fn [el] (and (some? (:pos el)) (not= "removed" (:diff el))))]
    (boolean (or (some placed? (js/Object.values (or (:nodes g) {})))
                 (some placed? (or (:boxes g) []))))))

(defn with-pos
  "Graph g with elk id `id` at cell `pos` — a drag's preview."
  [g id pos]
  (if (.startsWith id "n:")
    (assoc-in g [:nodes (.slice id 2) :pos] pos)
    (assoc-in g [:boxes-by-name (.slice id 2) :pos] pos)))

(defn with-cells
  "Graph g with each elk id of `cells` ({id [col row]}) at its cell."
  [g cells]
  ;; both maps copied once: with-pos would copy one per cell
  (let [nodes (merge {} (:nodes g))
        boxes (merge {} (:boxes-by-name g))]
    (doseq [[id cell] cells]
      (let [m (if (.startsWith id "n:") nodes boxes)
            k (.slice id 2)]
        (assoc! m k (assoc (get m k) :pos cell))))
    (assoc g :nodes nodes :boxes-by-name boxes)))

(defn snapshot
  "{elk-id [col row]}: the cell nearest each top-level element of a
  layout — where switching to manual layout puts it."
  [layout]
  (into {} (map (fn [c] [(:id c) (xy->cell (:x c) (:y c))]) (:children layout))))

(defn- shift [p d] {:x (+ (:x p) (:x d)) :y (+ (:y p) (:y d))})

(defn- shift-edge [e d]
  (cond-> (assoc e :sections (mapv (fn [s]
                                     (cond-> (assoc s :startPoint (shift (:startPoint s) d)
                                                    :endPoint (shift (:endPoint s) d))
                                       (some? (:bendPoints s)) (assoc :bendPoints (mapv #(shift % d) (:bendPoints s)))))
                                   (or (:sections e) [])))
    (some? (:labels e)) (assoc :labels (mapv #(merge % (shift % d)) (:labels e)))))

(defn- border-point
  "Where the line from rect r's center toward point q leaves r."
  [r q]
  (let [cx (+ (:x r) (/ (:width r) 2))
        cy (+ (:y r) (/ (:height r) 2))
        dx (- (:x q) cx)
        dy (- (:y q) cy)
        t (min (if (zero? dx) js/Infinity (/ (:width r) 2 (js/Math.abs dx)))
               (if (zero? dy) js/Infinity (/ (:height r) 2 (js/Math.abs dy))))]
    (if (js/isFinite t)
      {:x (+ cx (* dx t)) :y (+ cy (* dy t))}
      {:x cx :y cy})))

(defn- center [r] {:x (+ (:x r) (/ (:width r) 2)) :y (+ (:y r) (/ (:height r) 2))})

(defn- legs "The legs of a line through points `pts`: [[p q]]." [pts] (map vector pts (rest pts)))

(defn- line-edge
  "Edge e as one section through points `pts` — its ends, and between
  them where it bends — its label centered on the middle of the longest
  leg."
  [e pts]
  (let [a (first pts) b (last pts) bends (vec (rest (butlast pts)))
        leg-len (fn [[p q]] (+ (js/Math.abs (- (:x q) (:x p))) (js/Math.abs (- (:y q) (:y p)))))
        [p q] (apply max-key leg-len (legs pts))
        mid {:x (/ (+ (:x p) (:x q)) 2) :y (/ (+ (:y p) (:y q)) 2)}]
    (cond-> (-> e
                (assoc :sections [(cond-> {:id (str (:id e) "_s0") :startPoint a :endPoint b}
                                    (seq bends) (assoc :bendPoints bends))])
                (dissoc :junctionPoints))
      (some? (:labels e))
      (assoc :labels (mapv (fn [l] (assoc l :x (- (:x mid) (/ (:width l) 2))
                                          :y (- (:y mid) (/ (:height l) 2))))
                           (:labels e))))))

;; what two elements must share, in px, for an edge between them to run
;; level or plumb
(def ^:private MIN-SHARED 6)

(def ^:private LEN {"x" "width" "y" "height"})
(def ^:private OTHER {"x" "y" "y" "x"})
(defn- end "Where rect r ends on `axis`, \"x\" or \"y\"." [r axis] (+ (get r axis) (get r (LEN axis))))

(defn- shared
  "The range [lo hi] rects s and t share on `axis` — \"y\" their rows,
  \"x\" their columns — while apart on the other one; nil when they share
  less than MIN-SHARED."
  [s t axis]
  (let [o (OTHER axis)
        lo (max (get s axis) (get t axis))
        hi (min (end s axis) (end t axis))
        apart (or (<= (end s o) (get t o)) (<= (end t o) (get s o)))]
    (when (and apart (>= (- hi lo) MIN-SHARED)) [lo hi])))

(defn- facing-ends
  "From rect s's side facing rect t to t's side facing s, at `at` on
  `axis`: a level line for \"y\", a plumb one for \"x\"."
  [s t axis at]
  (let [q (OTHER axis)
        [a b] (if (<= (end s q) (get t q)) [(end s q) (get t q)] [(get s q) (end t q)])]
    [{q a axis at} {q b axis at}]))

(defn- outside?
  "Is v beyond rect r on `axis`, \"x\" or \"y\"?"
  [v r axis]
  (or (< v (get r axis)) (> v (end r axis))))

(defn- elbow
  "Ends and corner [a bend b] of a right-angled line from rect s to rect
  t: leaving s level and entering t plumb, or with `plumb-first` the other
  way round; nil when a leg would run through s or t. It leaves at
  fraction f of s's side — a half: the middle — and enters t where the
  edges of one pair nest: at f, or at 1 − f when it heads right and down
  or left and up."
  [s t plumb-first f]
  (let [g (if (= (< (:x (center s)) (:x (center t))) (< (:y (center s)) (:y (center t)))) (- 1 f) f)
        cs {:x (+ (:x s) (* f (:width s))) :y (+ (:y s) (* f (:height s)))}
        ct {:x (+ (:x t) (* g (:width t))) :y (+ (:y t) (* g (:height t)))}
        ;; u: the axis the first leg runs along, w the other
        [u w] (if plumb-first ["y" "x"] ["x" "y"])]
    (when (and (outside? (get cs w) t w) (outside? (get ct u) s u))
      [{u (if (< (get cs u) (get ct u)) (end s u) (get s u)) w (get cs w)}
       {u (get ct u) w (get cs w)}
       {u (get ct u) w (if (< (get cs w) (get ct w)) (get t w) (end t w))}])))

(defn- crosses?
  "Does the level or plumb leg from p to q run through rect r's inside?
  Asked for every edge and element on each step of a drag:
  fields read directly, as (:x p) compiles to a generic lookup."
  [p q r]
  (let [px (.-x p) py (.-y p) qx (.-x q) qy (.-y q)
        x0 (.-x r) y0 (.-y r) x1 (+ x0 (.-width r)) y1 (+ y0 (.-height r))]
    (if (identical? py qy)
      (and (< y0 py) (< py y1)
           (< (js/Math.max (js/Math.min px qx) x0) (js/Math.min (js/Math.max px qx) x1)))
      (and (< x0 px) (< px x1)
           (< (js/Math.max (js/Math.min py qy) y0) (js/Math.min (js/Math.max py qy) y1))))))

(defn- runs-through?
  "Does the line through points `pts` (a vector) run through rect r's
  inside?"
  [pts r]
  (let [n (dec (.-length pts))]
    (loop [i 0]
      (cond (>= i n) false
            (crosses? (aget pts i) (aget pts (inc i)) r) true
            :else (recur (inc i))))))

(defn- holds?
  "Does rect r hold rect q?"
  [r q]
  (and (<= (:x r) (:x q)) (<= (:y r) (:y q))
       (>= (+ (:x r) (:width r)) (+ (:x q) (:width q)))
       (>= (+ (:y r) (:height r)) (+ (:y q) (:height q)))))

;; ---- an end put somewhere along a side ---------------------------------------

(def ^:private SIDES ["top" "right" "bottom" "left"])

(defn- side-len [r side] (if (or (= side "top") (= side "bottom")) (:width r) (:height r)))

(defn- clamp-off
  "Offset `off` along a side `len` long, kept off its corners: at least
  half a cell from each end, or in the middle of a shorter side."
  [len off]
  (let [m (min (/ GRID 2) (/ len 2))]
    (max m (min (- len m) off))))

(defn- port
  "The end at [side off] of rect r — off px along the side from its top
  or left end: its point :p, and the way it leaves, along :axis, :sign 1
  or -1."
  [r [side off]]
  (let [o (clamp-off (side-len r side) off)]
    (case side
      "top" {:p {:x (+ (:x r) o) :y (:y r)} :axis "y" :sign -1}
      "bottom" {:p {:x (+ (:x r) o) :y (end r "y")} :axis "y" :sign 1}
      "left" {:p {:x (:x r) :y (+ (:y r) o)} :axis "x" :sign -1}
      {:p {:x (end r "x") :y (+ (:y r) o)} :axis "x" :sign 1})))

(defn- ahead?
  "Does point q lie beyond port pt's point, the way it leaves?"
  [pt q]
  (pos? (* (:sign pt) (- (get q (:axis pt)) (get (:p pt) (:axis pt))))))

(defn- joins
  "The line from port ps to port pt with no more than two bends, leaving
  and entering the way they face: straight, or across the middle of the
  gap, between ports facing one another; one bend between ports at a
  right angle. nil when they face otherwise."
  [ps pt]
  (let [a (:p ps) b (:p pt) u (:axis ps)]
    (if (= u (:axis pt))
      (when (and (ahead? ps b) (ahead? pt a))
        (let [o (OTHER u)]
          (if (= (get a o) (get b o))
            [a b]
            (let [m (/ (+ (get a u) (get b u)) 2)]
              [a {u m o (get a o)} {u m o (get b o)} b]))))
      (let [c {u (get b u) (:axis pt) (get a (:axis pt))}]
        (when (and (ahead? ps c) (ahead? pt c)) [a c b])))))

(defn- out-by
  "The point `d` px out from port pt's point, the way it leaves."
  [pt d]
  (assoc (:p pt) (:axis pt) (+ (get (:p pt) (:axis pt)) (* (:sign pt) d))))

(defn- simplified
  "Points `pts` without repeats and without the middle of a straight run."
  [pts]
  (let [pts (reduce (fn [out q] (if (= q (peek out)) out (conj out q))) [] pts)]
    (if (< (count pts) 3)
      pts
      (conj (into [(first pts)]
                  (keep (fn [[p q r]]
                          (when-not (or (= (:x p) (:x q) (:x r)) (= (:y p) (:y q) (:y r))) q))
                        (map vector pts (rest pts) (rest (rest pts)))))
            (last pts)))))

(defn- detours
  "Lines from port ps to port pt that step a cell out of each first and
  join the two steps with one bend, either way round."
  [ps pt]
  (let [a' (out-by ps GRID) b' (out-by pt GRID)]
    (map (fn [c] (simplified [(:p ps) a' c b' (:p pt)]))
         [{:x (:x b') :y (:y a')} {:x (:x a') :y (:y b')}])))

(defn- free-ports
  "The ports a free end on rect r may take, toward the other end's port
  q: on each side at fraction f, and on a side q faces the way of where
  a straight line from q meets it."
  [r f q]
  (mapcat (fn [side]
            (let [len (side-len r side)
                  s-axis (if (or (= side "top") (= side "bottom")) "y" "x")
                  along (OTHER s-axis)
                  o (- (get (:p q) along) (get r along))
                  straight (when (and (= s-axis (:axis q)) (= o (clamp-off len o))) o)]
              (map #(port r [side %]) (distinct (keep identity [straight (* f len)])))))
          SIDES))

(defn- path-length [pts]
  (reduce + (map (fn [[p q]] (+ (js/Math.abs (- (:x q) (:x p))) (js/Math.abs (- (:y q) (:y p)))))
                 (legs pts))))

(defn- fixed-route
  "The line from rect s to rect t with an end put on a side — `es` on s,
  `et` on t, one may be nil and is then free: of the lines from those
  ends running through none of `blockers`, the one with the fewest
  bends, then the shortest; when every line runs through one, the same
  among all."
  [s t es et f blockers]
  (let [fs (when (some? es) (port s es))
        ft (when (some? et) (port t et))
        pairs (cond (and fs ft) [[fs ft]]
                    fs (map (fn [p] [fs p]) (free-ports t f fs))
                    :else (map (fn [p] [p ft]) (free-ports s f ft)))
        lines (mapcat (fn [[ps pt]] (if-let [j (joins ps pt)] [j] (detours ps pt))) pairs)
        blocked? (fn [pts] (.some blockers (fn [r] (runs-through? pts r))))
        score (fn [pts] [(if (blocked? pts) 1 0) (- (count pts) 2) (path-length pts)])
        better? (fn [[a1 a2 a3] [b1 b2 b3]]
                  (or (< a1 b1) (and (= a1 b1) (or (< a2 b2) (and (= a2 b2) (< a3 b3))))))]
    (:pts (reduce (fn [best pts]
                    (let [sc (score pts)]
                      (if (or (nil? best) (better? sc (:score best))) {:pts pts :score sc} best)))
                  nil lines))))

(defn- route-edge
  "Edge e from rect s to rect t: level through the rows they share, else
  plumb through the columns they share, else bent once at a right angle
  — leaving s along the longer way to t first — else straight border to
  border. The first of these that runs through none of `obstacles`
  (vectors of rects; but s, t and the boxes holding them) wins, else the first. The `n` edges
  between the same two share the range evenly, e the `i`th. An end put
  on a side — `es` on s, `et` on t, [side off] — stays there: see
  fixed-route, which s and t block too."
  [e s t i n obstacles es et]
  (let [f (/ (inc i) (inc n))
        wide (>= (js/Math.abs (- (:x (center t)) (:x (center s))))
                 (js/Math.abs (- (:y (center t)) (:y (center s)))))
        ;; s, t and the boxes holding them: every rect holds itself
        in-way (fn [r] (not (or (holds? r s) (holds? r t))))]
    (if (or (some? es) (some? et))
      (line-edge e (fixed-route s t es et f (into [s t] (mapcat #(.filter % in-way)) obstacles)))
      (let [routes (keep identity [(some (fn [axis] (when-let [[lo hi] (shared s t axis)]
                                                      (facing-ends s t axis (+ lo (* f (- hi lo))))))
                                         ["y" "x"])
                                   (elbow s t (not wide) f)
                                   (elbow s t wide f)])
            clear? (fn [pts]
                     (not (.some obstacles
                                 (fn [rs] (.some rs (fn [r] (and (runs-through? pts r) (in-way r))))))))]
        (line-edge e (or (first (filter clear? routes))
                         (first routes)
                         [(border-point s (center t)) (border-point t (center s))]))))))

(defn end-points
  "[{:x :y}]: the ends of the edges of placed `layout` routed by hand —
  those a drag can put along a side."
  [layout]
  (vec (mapcat (fn [e]
                 (when-let [sec (first (:sections e))]
                   (when (:routed e) [(:startPoint sec) (:endPoint sec)])))
               (or (:edges layout) []))))

(defn- abs-rects
  "{elk-id {:x :y :width :height}} of every node and box, in root
  coordinates."
  [layout]
  (let [out (js/Map.)]
    ((fn walk [parent ox oy]
       (doseq [c (or (:children parent) [])]
         (let [x (+ ox (:x c)) y (+ oy (:y c))]
           (.set out (:id c) {:x x :y y :width (:width c) :height (:height c)})
           (walk c x y))))
     layout 0 0)
    out))

(defn- edge-extent
  "The far corners of edges' points and labels: [{:x :y}]."
  [edges]
  (mapcat (fn [e]
            (concat (mapcat (fn [s] (concat [(:startPoint s) (:endPoint s)] (or (:bendPoints s) [])))
                            (or (:sections e) []))
                    (map (fn [l] {:x (+ (:x l) (:width l)) :y (+ (:y l) (:height l))}) (or (:labels e) []))))
          edges))

(defn- hand-placed?
  "Are the contents of layout element (or root) `c` placed by hand: has
  one of them a :pos in g?"
  [g c]
  (boolean (some #(some? (pos-of g (:id %))) (or (:children c) []))))

(defn- place-on-cells
  "Elements `kids` of one container, each on its :pos cell counted from
  `origin`, those without one in a row under the rest."
  [g kids origin]
  (let [cell (fn [c] (some-> (pos-of g (:id c)) (cell->xy origin)))
        bottom (reduce max (:y origin) (keep (fn [c] (when-let [p (cell c)] (+ (:y p) (:height c)))) kids))
        strip-y (up-to-grid (+ bottom STRIP-GAP))]
    ;; x: where the next one without a cell goes
    (loop [i 0 x (:x origin) out #js []]
      (if (>= i (count kids))
        out
        (let [c (nth kids i)
              p (cell c)]
          (.push out (merge c (or p {:x x :y strip-y})))
          (recur (inc i) (if (some? p) x (up-to-grid (+ x (:width c) STRIP-GAP))) out))))))

(defn- place-box
  "Box `b` with its contents placed — innermost first, as their sizes
  set its own: on their cells when it is placed by hand inside, and
  then as big as they need, else as laid out. `manual` (a js/Set)
  collects the boxes placed by hand inside."
  [g b manual]
  (if (empty? (or (:children b) []))
    b
    (let [kids (mapv #(place-box g % manual) (:children b))]
      (if (hand-placed? g b)
        (let [pad (or (:pad b) DEFAULT-PAD)
              kids' (place-on-cells g kids (inner-origin b))]
          (.add manual (:id b))
          (assoc b :children kids'
                 :width (max (or (:width (:min b)) 0)
                             (+ (reduce max 0 (map #(+ (:x %) (:width %)) kids')) (:right pad)))
                 :height (max (or (:height (:min b)) 0)
                              (+ (reduce max 0 (map #(+ (:y %) (:height %)) kids')) (:bottom pad)))))
        (assoc b :children kids)))))

(defn- ancestors-of
  "Elk id `id`'s boxes, innermost first, as elk ids."
  [parent-of id]
  (loop [b (get parent-of id) out []]
    (if (nil? b) out (recur (get parent-of (str "b:" b)) (conj out (str "b:" b))))))

(defn- child-of
  "The element directly in container `k` (elk id, or \"root\") holding
  elk id `id` — `id` itself when it is directly in `k`."
  [parent-of k id]
  (let [chain (into [id] (ancestors-of parent-of id))]
    (if (= k "root")
      (last chain)
      (some (fn [[inner outer]] (when (= outer k) inner)) (map vector chain (rest chain))))))

(defn place
  "Layered `layout` of graph g with each element that has a :pos moved
  to its cell — counted inside its box for a nested one — and those
  without one, in a container placed by hand, in a row under the rest.
  An edge whose ends kept their places relative to one another moves
  along (a self-loop, an edge inside a box laid out as before); every
  other edge in a container placed by hand is routed by route-edge, its
  ends put on a side kept (g's edges' :ends), and marked :routed."
  [layout g]
  (let [manual (js/Set.)
        kids (mapv #(place-box g % manual) (or (:children layout) []))
        kids' (place-on-cells g kids ROOT-ORIGIN)
        placed (assoc layout :children kids')
        _ (.add manual "root")
        old-rects (abs-rects layout)
        rects (abs-rects placed)
        po (:parent-of g)
        origin (fn [rs k] (if (= k "root") {:x 0 :y 0} (.get rs k)))
        ;; how far elk id `id` moved inside container k
        moved (fn [k id]
                (let [o (origin old-rects k) n (origin rects k)
                      a (.get old-rects id) b (.get rects id)]
                  {:x (- (- (:x b) (:x n)) (- (:x a) (:x o)))
                   :y (- (- (:y b) (:y n)) (- (:y a) (:y o)))}))
        ;; what an edge may run through: the top-level elements — a box
        ;; standing for all it holds — and all inside the top-level
        ;; elements holding its ends
        tops (mapv #(.get rects (:id %)) kids')
        inside (let [m (js/Map.)]
                 (doseq [[id r] (.entries rects)]
                   (let [k (top-id po id)]
                     (when (not= k id)
                       (when-not (.has m k) (.set m k #js []))
                       (.push (.get m k) r))))
                 m)
        container (fn [e] (if (nil? (:container e)) "root" (:container e)))
        ;; the edges between the same two elements, either way: how many,
        ;; and how many came before each
        pair (fn [e] (let [s (first (:sources e)) t (first (:targets e))]
                       (js/JSON.stringify (if (< s t) [s t] [t s]))))
        routed? (fn [e] (.has manual (container e)))
        ;; the ends put on a side, by edge id: {elk-id [side off]}
        ends-of (into {} (map (fn [e] [(:id e) (:ends e)]) (or (:edges g) [])))
        totals (frequencies (map pair (filter routed? (or (:edges layout) []))))
        seen (js/Map.)
        edges (mapv (fn [e]
                      (let [k (container e)
                            s (first (:sources e))
                            t (first (:targets e))]
                        (cond
                          (not (routed? e)) e
                          (not (and (.has rects s) (.has rects t))) e
                          ;; moved as one: a self-loop, or both ends in an
                          ;; element whose inside is as laid out
                          (or (= s t)
                              (let [ks (child-of po k s)]
                                (and (= ks (child-of po k t)) (not (.has manual ks)))))
                          (shift-edge e (moved k s))
                          :else
                          (let [kp (pair e) i (or (.get seen kp) 0)
                                st (top-id po s) tt (top-id po t)]
                            (.set seen kp (inc i))
                            (assoc (route-edge e (.get rects s) (.get rects t) i (get totals kp)
                                               (filterv some? [tops (.get inside st) (when (not= st tt) (.get inside tt))])
                                               (get (get ends-of (:id e)) s) (get (get ends-of (:id e)) t))
                                   :container "root" :routed true)))))
                    (or (:edges layout) []))
        root-edges (filter #(= "root" (container %)) edges)]
    (assoc placed
           :edges edges
           :width (+ GRID (reduce max 0 (concat (map (fn [c] (+ (:x c) (:width c))) kids')
                                                (map :x (edge-extent root-edges)))))
           :height (+ GRID (reduce max 0 (concat (map (fn [c] (+ (:y c) (:height c))) kids')
                                                 (map :y (edge-extent root-edges))))))))

(defn- under
  "The elements of placed `layout` under point p (root coordinates),
  outermost first: [[elk-id parent-id]]."
  [layout p]
  ((fn walk [parent ox oy]
     (mapcat (fn [c]
               (let [x (+ ox (:x c)) y (+ oy (:y c))]
                 (when (and (<= x (:x p) (+ x (:width c))) (<= y (:y p) (+ y (:height c))))
                   (cons [(:id c) (:id parent)] (walk c x y)))))
             (or (:children parent) [])))
   layout 0 0))

(defn element-at
  "The elk id of the element of a placed layout under point p (root
  coordinates) — the innermost, a node before a box, the last drawn
  first — or nil."
  [layout p]
  (let [hits (map first (under layout p))]
    (or (last (filter #(.startsWith % "n:") hits))
        (last hits))))

(defn- locate
  "[element parent abs-origin-of-parent] of elk id `id` in placed
  `layout`, or nil."
  [layout id]
  ((fn walk [parent ox oy]
     (some (fn [c]
             (if (= id (:id c))
               [c parent {:x ox :y oy}]
               (walk c (+ ox (:x c)) (+ oy (:y c)))))
           (or (:children parent) [])))
   layout 0 0))

(defn frame
  "Where elk id `id` sits in placed `layout`, in root coordinates: :at
  its top-left, :origin where the cells of its container start, and
  :cell the cell nearest it there; nil when not in the layout."
  [layout id]
  (when-let [[c parent po] (locate layout id)]
    (let [io (if (= "root" (:id parent)) ROOT-ORIGIN (inner-origin parent))
          origin {:x (+ (:x po) (:x io)) :y (+ (:y po) (:y io))}
          at {:x (+ (:x po) (:x c)) :y (+ (:y po) (:y c))}]
      {:origin origin :at at :cell (xy->cell (:x at) (:y at) origin)})))

(defn pins
  "{elk-id [col row]}: the cells to write along with moving elk id
  `id` of placed `layout` (of graph g), so that nothing else jumps: in
  each container up to it not yet placed by hand, all it holds where it
  is now; each box holding it that has no :pos yet, where it is now."
  [layout g id]
  (let [boxes (reverse (ancestors-of (:parent-of g) id))
        chain (map vector (cons "root" boxes) (concat boxes [id]))
        node-of (fn [k] (if (= k "root") layout (first (locate layout k))))]
    (reduce (fn [out [k next-id]]
              (let [c (node-of k)]
                (cond
                  (not (hand-placed? g c))
                  (into out (map (fn [kid] [(:id kid) (:cell (frame layout (:id kid)))]) (:children c)))
                  (and (not= next-id id) (nil? (pos-of g next-id)))
                  (assoc out next-id (:cell (frame layout next-id)))
                  :else out)))
            {} chain)))

;; ---- dragging an edge's end -------------------------------------------------

(defn with-end
  "Graph g with edge `edge-id`'s end at elk id `id` put at `anchor`
  ([side off]), or free again for nil — a drag's preview."
  [g edge-id id anchor]
  (assoc g :edges (mapv (fn [e]
                          (if (= edge-id (:id e))
                            (let [ends (or (:ends e) {})]
                              (assoc e :ends (if (some? anchor) (assoc ends id anchor) (dissoc ends id))))
                            e))
                        (or (:edges g) []))))

;; how near, in px, a press must come to an edge's end to take it
(def ^:private END-REACH 8)

(defn end-at
  "{:edge :end} — the edge of placed `layout` routed by hand whose end is
  under point p, and the elk id of the element that end is on; on ends
  that coincide, edge `prefer` (an id, may be nil), else the one drawn
  last. nil when none."
  [layout p prefer]
  (let [near? (fn [q] (and (<= (js/Math.abs (- (:x q) (:x p))) END-REACH)
                           (<= (js/Math.abs (- (:y q) (:y p))) END-REACH)))
        hits (mapcat (fn [e]
                       (when-let [sec (first (:sections e))]
                         (when (:routed e)
                           (keep identity [(when (near? (:startPoint sec)) {:edge (:id e) :end (first (:sources e))})
                                           (when (near? (:endPoint sec)) {:edge (:id e) :end (first (:targets e))})]))))
                     (or (:edges layout) []))]
    (or (first (filter #(= prefer (:edge %)) hits)) (last hits))))

(defn- abs-rect
  "Elk id `id`'s rect in placed `layout`, in root coordinates, or nil."
  [layout id]
  (when-let [[c _ po] (locate layout id)]
    {:x (+ (:x po) (:x c)) :y (+ (:y po) (:y c)) :width (:width c) :height (:height c)}))

(defn end-anchor
  "[side off]: where on elk id `id` of placed `layout` an end dragged to
  point p goes — the side nearest p, as far along it as p, on half
  cells and off its corners. nil when `id` isn't in the layout."
  [layout id p]
  (when-let [r (abs-rect layout id)]
    (let [x1 (end r "x") y1 (end r "y")
          cx (max (:x r) (min x1 (:x p)))
          cy (max (:y r) (min y1 (:y p)))
          dist {"top" (js/Math.hypot (- (:x p) cx) (- (:y p) (:y r)))
                "bottom" (js/Math.hypot (- (:x p) cx) (- (:y p) y1))
                "left" (js/Math.hypot (- (:x p) (:x r)) (- (:y p) cy))
                "right" (js/Math.hypot (- (:x p) x1) (- (:y p) cy))}
          side (reduce (fn [a b] (if (< (get dist b) (get dist a)) b a)) SIDES)
          len (side-len r side)
          off (if (or (= side "top") (= side "bottom")) (- cx (:x r)) (- cy (:y r)))
          step (/ GRID 2)]
      [side (clamp-off len (* step (js/Math.round (/ off step))))])))
