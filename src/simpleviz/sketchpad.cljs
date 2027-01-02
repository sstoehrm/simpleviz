(ns simpleviz.sketchpad
  (:require [simpleviz.canvas :as canvas]
            [simpleviz.editor :as editor]
            [simpleviz.sketch :as sk]
            [sketch]))

;; The sketch editor: a node's :sketch large over the page, its objects
;; drawn, moved and resized. Each finished change is saved as the node's
;; attribute, so undo, steps and live reload are the graph's own. Open
;; is state's :sketch:
;;   {:id node id  :ro view only  :objs the objects shown  :sel the
;;    indexes of those selected, ascending
;;    :tool  :color  :fill for what is drawn next  :typing {:i :text :obj}
;;    :view the part shown when zoomed in {:x :y :w :h}, nil: all of it
;;    :grab is Space held, so a drag moves that part
;;    :files the pictures to pick from  :query  :error}
;; DOM-only, like canvas; app hands it what it needs (init!).

(def ^:private env (atom nil))

(defn init!
  "Give the editor the page's {:state :post! (a batch of ops, errors in
  state's :edit-error) :file-url}."
  [m]
  (reset! env m))

(defn- state [] (:state @env))
(defn- pad [] (:sketch @(state)))
(defn- patch! [m] (swap! (state) update :sketch (fn [p] (when (some? p) (merge p m)))))

(defn- node-of [st] (get (:nodes (or (:graph st) {})) (:id (:sketch st))))
(defn- attrs-of [st] (or (:attrs (or (node-of st) {})) {}))
(defn- target [id] {:section "nodes" :id id})
(defn- size-now [] (sketch/size (attrs-of @(state))))

;; --- saving ---------------------------------------------------------------

;; saves run one after the other; what is drawn meanwhile waits in
;; `wanted` (node id -> objects) and goes as one
(def ^:private chain (atom (js/Promise.resolve)))
(def ^:private pending (atom 0))
(def ^:private wanted (js/Map.))
;; edits saved since the editor opened: what its undo may take back
(def ^:private posted (atom 0))
;; the press being dragged: {:kind :sel :handle :start :pts :objs}, :objs
;; what shows until it is let go, :sel the indexes selected meanwhile; a
;; "move" has the object pressed as :pressed, an "area" its corner :to and
;; what was selected :before
(def ^:private gesture (atom nil))

(defn- same? [a b] (= (js/JSON.stringify a) (js/JSON.stringify b)))

(defn adopt!
  "Show the sketch as the graph has it now — unless a change of your own
  is under way — and close when its node or sketch is gone."
  []
  (when (and (some? @env) (some? (pad)) (some? (:graph @(state))) (zero? @pending) (nil? @gesture))
    (let [objs (sketch/objects (attrs-of @(state)))
          p (pad)]
      (cond
        (nil? objs) (swap! (state) assoc :sketch nil)
        (and (nil? (:typing p)) (not (same? objs (:objs p))))
        (patch! {:objs objs :sel (if (= (count objs) (count (:objs p))) (:sel p) [])})))))

(defn- ^:async post-one! [ops undo?]
  (try
    (js-await ((:post! @env) ops))
    (let [err (:edit-error @(state))]
      (if (some? err)
        (do (swap! (state) assoc :edit-error nil)
            (patch! {:error err}))
        (do (swap! posted (if undo? dec inc))
            (patch! {:error nil}))))
    (catch :default _ (patch! {:error "Not saved: the simpleviz server does not answer."}))))

(defn- ^:async run! [job]
  (js-await (job))
  (swap! pending dec)
  (adopt!))

(defn- queue! [job]
  (swap! pending inc)
  (swap! chain (fn [p] (.then p (fn [] (run! job))))))

(defn- send! [ops] (queue! (fn [] (post-one! ops false))))

(defn- save! []
  (let [{:keys [id objs]} (pad)
        waiting? (.has wanted id)]
    (.set wanted id objs)
    (when-not waiting?
      (queue! (fn []
                (let [objs (.get wanted id)]
                  (.delete wanted id)
                  (post-one! [(editor/set-attr-op (target id) "sketch" (sk/edn objs) false)] false)))))))

(defn- change!
  "The sketch is `objs` now, with those at the indexes `sel` selected."
  [objs sel]
  (patch! {:objs objs :sel sel})
  (save!))

(defn- undo! []
  (queue! (fn []
            (if (pos? @posted)
              (post-one! [{:op "undo"}] true)
              (patch! {:error "Nothing to undo in this sketch."})))))

(defn- ratio-edn [[w h]] (str "[" w " " h "]"))

;; --- open and close -------------------------------------------------------

(defn open!
  "Open the sketch of node `id`, to look at only when `ro?`; a node
  without one gets an empty one."
  [id ro?]
  (let [objs (sketch/objects (or (:attrs (get (:nodes (:graph @(state))) id)) {}))]
    (when (or (some? objs) (not ro?))
      (reset! gesture nil)
      (swap! (state) assoc :chord nil
             :sketch {:id id :ro ro? :objs (or objs []) :sel [] :tool "select" :color nil :fill false
                      :typing nil :view nil :grab false :files nil :query "" :error nil})
      (when (nil? objs)
        (send! [(editor/set-attr-op (target id) "sketch" "[]" false)
                (editor/set-attr-op (target id) "sketch-ratio" (ratio-edn sketch/DEFAULT-RATIO) false)]))
      (reset! posted 0))))

(declare commit-typing!)

(defn- close! []
  (commit-typing!)
  (reset! gesture nil)
  (swap! (state) assoc :sketch nil))

;; --- text -----------------------------------------------------------------

(defn- takes-text? [o] (contains? #{"rect" "ellipse" "text"} (:shape o)))

(defn- type-into! [i]
  (patch! {:sel [i] :tool "select" :typing {:i i :text (or (:text (get (:objs (pad)) i)) "")}}))

(defn- commit-typing!
  "Take the text typed. Runs again when the field then leaves the page
  and blurs, with nothing left to do."
  []
  (when-let [{:keys [i text obj]} (:typing (pad))]
    (let [objs (:objs (pad))
          blank? (= "" (.trim text))]
      (patch! {:typing nil})
      (cond
        (some? obj) (when-not blank? (change! (conj objs (assoc obj :text text)) [(count objs)]))
        (nil? (get objs i)) nil
        (= text (or (:text (get objs i)) "")) nil
        (and blank? (= "text" (:shape (get objs i)))) (change! (sk/without objs [i]) [])
        blank? (change! (assoc objs i (dissoc (get objs i) :text)) [i])
        :else (change! (assoc objs i (assoc (get objs i) :text text)) [i])))))

(defn- typing-view
  "The field over the object typed into, as large as it draws there."
  [{:keys [typing objs]} area]
  (let [o (or (:obj typing) (get objs (:i typing)))
        free? (= "text" (:shape o))
        b (sk/bounds (if free? (assoc o :text (str (:text typing) "MM")) o) canvas/measure)
        pct (fn [v of] (str (* 100 (/ v of)) "%"))
        lines (count (.split (:text typing) "\n"))]
    [:textarea
     {:id "sketch-text" :aria-label "Text" :value (:text typing) :spellcheck "false"
      :style {:left (pct (- (:x b) (:x area)) (:w area)) :top (pct (- (:y b) (:y area)) (:h area))
              :width (pct (js/Math.max 20 (:w b)) (:w area))
              :height (pct (if free? (* 1.25 (sk/font-size o) lines) (:h b)) (:h area))
              :text-align (if free? "left" "center")
              :font-size (str (* 100 (/ (sk/font-size o) (:w area))) "cqw")}
      :on-render (fn [{:keys [node lifecycle]}]
                   (when (= lifecycle "mount") (.focus node) (.select node)))
      :on-input (fn [e] (let [v (.. e -target -value)]
                          (patch! {:typing (assoc (:typing (pad)) :text v)})))
      :on-keydown (fn [e]
                    (.stopPropagation e)
                    (cond (= (.-key e) "Escape") (patch! {:typing nil})
                          (and (= (.-key e) "Enter") (not (.-shiftKey e)))
                          (do (.preventDefault e) (commit-typing!))))
      :on-blur (fn [_] (commit-typing!))}]))

;; --- the canvas -----------------------------------------------------------

(defn- whole-area [] (canvas/sketch-area (:objs (pad)) (sketch/page (size-now))))
(defn- area-now [] (or (:view (pad)) (whole-area)))

(defn- zoom!
  "Zoom by `factor` around page point `at` [x y], nil: the middle."
  [factor at]
  (let [a (area-now)
        [x y] (or at [(+ (:x a) (/ (:w a) 2)) (+ (:y a) (/ (:h a) 2))])]
    (patch! {:view (sk/zoomed a (whole-area) x y factor)})))

(defn- paint! []
  (when-let [el (js/document.getElementById "sketch-canvas")]
    (let [{:keys [objs sel typing ro]} (pad)
          shown (or (:objs (or @gesture {})) objs)
          ;; the field shows the text typed into
          shown (if (and (some? typing) (some? (get shown (:i typing))))
                  (let [o (get shown (:i typing))]
                    (assoc shown (:i typing) (if (= "text" (:shape o)) nil (dissoc o :text))))
                  shown)]
      (canvas/paint-sketch! el {:objs shown :size (size-now) :area (area-now)
                                :sel (cond ro [] (some? @gesture) (:sel @gesture) :else sel)
                                :marquee (let [g (or @gesture {})] (when (= "area" (:kind g)) [(:start g) (:to g)]))
                                :pictures (or (:pictures (or (node-of @(state)) {})) {})}))))

(defn- point-of [e]
  (let [el (js/document.getElementById "sketch-canvas")
        r (.getBoundingClientRect el)
        a (area-now)
        k (/ (:w a) (.-width r))]
    {:x (+ (:x a) (* k (- (.-clientX e) (.-left r))))
     :y (+ (:y a) (* k (- (.-clientY e) (.-top r))))
     ;; units a pixel: how near counts as on
     :k k}))

(defn- handle-at
  "The handle at x, y: of the one object in `os`, or of several together."
  [os x y k]
  (some (fn [h] (when (and (<= (js/Math.abs (- x (:x h))) (* 8 k)) (<= (js/Math.abs (- y (:y h))) (* 8 k))) h))
        (cond (empty? os) []
              (= 1 (count os)) (sk/handles (first os) canvas/measure)
              :else (sk/frame-handles os canvas/measure))))

(defn- with-look
  "Object o in the color and fill chosen for what is drawn next."
  [o {:keys [color fill]}]
  (cond-> o
    (and (some? color) (not= "image" (:shape o))) (assoc :color color)
    (and fill (contains? #{"rect" "ellipse"} (:shape o))) (assoc :fill true)))

(defn- area-from!
  "Start selecting the area dragged from x, y, joining `before`."
  [x y before objs]
  (patch! {:sel before})
  (reset! gesture {:kind "area" :sel before :before before :start [x y] :to [x y] :objs objs}))

(defn- joined [a b n] (filterv (fn [i] (or (.includes a i) (.includes b i))) (range n)))

(defn- wheel! [e]
  (.preventDefault e)
  (when-not (zero? (.-deltaY e))
    (let [{:keys [x y]} (point-of e)]
      (zoom! (if (neg? (.-deltaY e)) 1.1 (/ 1 1.1)) [x y]))))

(defn- pan-from!
  "Start moving the part shown."
  [e sel]
  (.preventDefault e)
  (try (.setPointerCapture (.-currentTarget e) (.-pointerId e)) (catch :default _ nil))
  (reset! gesture {:kind "pan" :sel sel :start [(.-clientX e) (.-clientY e)] :area (area-now) :k (:k (point-of e))}))

(declare press-tool!)

(defn- press! [e]
  (commit-typing!)
  (let [{:keys [grab ro sel]} (pad)]
    (if (or (= 1 (.-button e)) (and (zero? (.-button e)) (or grab ro)))
      (pan-from! e sel)
      (press-tool! e))))

(defn- press-tool! [e]
  (let [{:keys [objs sel tool ro] :as p} (pad)
        {:keys [x y k]} (point-of e)]
    (when (and (not ro) (zero? (.-button e)))
      (try (.setPointerCapture (.-currentTarget e) (.-pointerId e)) (catch :default _ nil))
      (case tool
        "select"
        (let [os (sk/picked objs sel)
              h (when (every? (fn [o] (nil? (sketch/problem o))) os) (handle-at os x y k))
              i (when (nil? h) (sk/hit objs x y (* 6 k) canvas/measure))]
          (cond (some? h) (reset! gesture {:kind "resize" :sel sel :handle (:id h) :start [x y] :objs objs})
                (and (some? i) (.-shiftKey e))
                (patch! {:sel (if (.includes sel i) (filterv (fn [j] (not= i j)) sel) (joined sel [i] (count objs)))})
                (some? i) (let [sel (if (.includes sel i) sel [i])]
                            (patch! {:sel sel})
                            (reset! gesture {:kind "move" :sel sel :pressed i :start [x y] :objs objs}))
                :else (area-from! x y (if (.-shiftKey e) sel []) objs)))
        "area" (area-from! x y (if (.-shiftKey e) sel []) objs)
        "text"
        (let [i (sk/hit objs x y (* 6 k) canvas/measure)]
          ;; the field must outlive this press, which takes the focus
          (.preventDefault e)
          ;; a label there already; in a shape a new one goes, a double
          ;; click types into the shape itself
          (if (and (some? i) (= "text" (:shape (get objs i))))
            (type-into! i)
            (patch! {:sel [] :tool "select"
                     :typing {:i nil :text "" :obj (with-look {:shape "text" :at [(js/Math.round x) (js/Math.round (- y 9))] :text ""} p)}})))
        ("rect" "ellipse" "line" "arrow" "pen")
        (reset! gesture {:kind "draw" :sel [] :start [x y] :pts [[x y]] :objs objs})
        nil))))

(defn- drag-tool! [e]
  (when-let [{:keys [kind sel handle start pts before]} @gesture]
    (let [{:keys [objs tool] :as p} (pad)
          {:keys [x y]} (point-of e)
          [x0 y0] start
          page (sketch/page (size-now))]
      (swap! gesture merge
             (case kind
               "move" {:objs (sk/replaced objs sel (sk/move (sk/picked objs sel) (- x x0) (- y y0) page canvas/measure))}
               "resize" (let [os (sk/picked objs sel)
                              o (first os)]
                          {:objs (sk/replaced objs sel
                                              (if (= 1 (count os))
                                                [(sk/resize o handle x y (or (.-shiftKey e) (= "image" (:shape o))) canvas/measure)]
                                                (sk/resize-all os handle x y (.-shiftKey e) canvas/measure)))})
               "area" {:to [x y] :sel (joined before (sk/in-area objs start [x y] canvas/measure) (count objs))}
               "draw" (let [pts (if (= tool "pen") (conj pts [x y]) [start [x y]])
                            o (sk/drawn tool pts page)]
                        {:pts pts :objs (if (some? o) (conj objs (with-look o p)) objs)})))
      (paint!))))

(defn- drag! [e]
  (let [{:keys [kind start area k]} (or @gesture {})]
    (if (= kind "pan")
      (let [[x0 y0] start]
        (when (some? (:view (pad)))
          (patch! {:view (sk/panned area (whole-area)
                                    (- (:x area) (* k (- (.-clientX e) x0)))
                                    (- (:y area) (* k (- (.-clientY e) y0))))})))
      (drag-tool! e))))

(defn- release! [_]
  (when-let [{:keys [kind sel pressed pts] :as g} @gesture]
    (reset! gesture nil)
    (let [{:keys [objs tool] :as p} (pad)]
      (case kind
        "draw"
        (let [o (sk/drawn tool pts (sketch/page (size-now)))]
          ;; the pen stays in hand, for the next stroke
          (when-not (= tool "pen") (patch! {:tool "select"}))
          (if (some? o)
            (change! (conj objs (with-look o p)) (if (= tool "pen") [] [(count objs)]))
            (paint!)))
        "area" (do (patch! {:sel sel :tool "select"}) (paint!))
        "pan" (paint!)
        (cond (not (same? objs (:objs g))) (change! (:objs g) sel)
              ;; a click on one of several selects it alone
              (some? pressed) (do (patch! {:sel [pressed]}) (paint!))
              :else (paint!))))
    (adopt!)))

(defn- cancel-gesture! []
  (reset! gesture nil)
  (paint!)
  (adopt!))

(defn- enter-text! [e]
  (let [{:keys [objs ro]} (pad)
        {:keys [x y k]} (point-of e)
        i (sk/hit objs x y (* 6 k) canvas/measure)]
    (when (and (not ro) (some? i) (takes-text? (get objs i))) (type-into! i))))

;; --- pictures -------------------------------------------------------------

(defn- ^:async pick-pictures! []
  (patch! {:files [] :query "" :sel []})
  (try
    (let [st @(state)
          q (str "?file=" (js/encodeURIComponent (or (:path (:graph st)) "")))
          out (js-await (.json (js-await (js/fetch (str "api/pictures" q)))))]
      (patch! {:files (:files out) :loaded true}))
    (catch :default _ (patch! {:files nil :tool "select" :error "The pictures could not be listed."}))))

(defn- ^:async add-picture! [{:keys [path src]}]
  (patch! {:files nil :tool "select"})
  (let [img (js/Image.)
        [pw ph] (sketch/page (size-now))]
    (set! (.-src img) ((:file-url @env) path))
    (try
      (js-await (.decode img))
      (let [w (if (pos? (.-naturalWidth img)) (.-naturalWidth img) 150)
            h (if (pos? (.-naturalHeight img)) (.-naturalHeight img) 150)
            ;; half the page, in the middle
            k (js/Math.min (/ pw 2 w) (/ ph 2 h))
            w (js/Math.max 1 (js/Math.round (* k w)))
            h (js/Math.max 1 (js/Math.round (* k h)))]
        (when-let [{:keys [objs]} (pad)]
          (change! (conj objs {:shape "image" :src src :at [(js/Math.round (/ (- pw w) 2)) (js/Math.round (/ (- ph h) 2))] :size [w h]})
                   [(count objs)])))
      (catch :default _ (patch! {:error (str path " is not a picture the browser shows.")})))))

(defn- pictures-view [{:keys [files query loaded]}]
  (let [found (editor/match-choices (mapv :path files) query)
        by-path (into {} (map (fn [f] [(:path f) f]) files))]
    [:div {:class "sketch-pictures"}
     [:input {:type "search" :placeholder "find a picture" :aria-label "Find a picture" :value query
              :on-render (fn [{:keys [node lifecycle]}] (when (= lifecycle "mount") (.focus node)))
              :on-input (fn [e] (patch! {:query (.. e -target -value)}))}]
     (into [:div {:class "sketch-picture-list"}]
           (if (empty? found)
             [[:p (cond (not loaded) "loading…"
                        (empty? files) "No pictures in the served folder: put a .png, .svg, .jpg, .gif or .webp there."
                        :else "No such picture.")]]
             (mapv (fn [path]
                     [:button {:type "button" :key path :title path
                               :on-click (fn [_] (add-picture! (get by-path path)))}
                      [:img {:src ((:file-url @env) path) :alt "" :loading "lazy"}]
                      [:span path]])
                   (take 100 found))))]))

;; --- the tools ------------------------------------------------------------

(def ^:private TOOLS
  [["select" "Select" "v"] ["area" "Area" "s"] ["rect" "Rectangle" "r"] ["ellipse" "Ellipse" "o"] ["line" "Line" "l"]
   ["arrow" "Arrow" "a"] ["text" "Text" "t"] ["pen" "Pen" "p"] ["image" "Picture" "i"]])

;; readable on a light and on a dark page
(def ^:private COLORS
  [["red" "#e03131"] ["orange" "#e8590c"] ["green" "#2f9e44"] ["blue" "#1971c2"] ["purple" "#9c36b5"] ["grey" "#868e96"]])

(defn- take-tool! [tool]
  (commit-typing!)
  ;; what is selected stays for an area, which Shift adds to it
  (patch! {:tool tool :files nil :sel (if (= tool "area") (:sel (pad)) [])})
  (when (= tool "image") (pick-pictures!)))

(defn- restyle!
  "Give each selected object `f`, and what is drawn next `m`."
  [m f]
  (let [{:keys [objs sel]} (pad)]
    (patch! m)
    (when (seq sel) (change! (sk/replaced objs sel (mapv f (sk/picked objs sel))) sel))))

(defn- remove! []
  (let [{:keys [objs sel]} (pad)]
    (when (seq sel) (change! (sk/without objs sel) []))))

(defn- last-of
  "The last indexes of n objects, as many as `sel`."
  [n sel]
  (vec (range (- n (count sel)) n)))

(defn- duplicate! []
  (let [{:keys [objs sel]} (pad)]
    (when (seq sel)
      (change! (into objs (sk/move (sk/picked objs sel) 12 12 (sketch/page (size-now)) canvas/measure))
               (last-of (+ (count objs) (count sel)) sel)))))

(defn- to-front! []
  (let [{:keys [objs sel]} (pad)]
    (when (seq sel) (change! (sk/to-front objs sel) (last-of (count objs) sel)))))

(defn- to-back! []
  (let [{:keys [objs sel]} (pad)]
    (when (seq sel) (change! (sk/to-back objs sel) (vec (range (count sel)))))))

(defn- nudge! [dx dy]
  (let [{:keys [objs sel]} (pad)]
    (when (seq sel)
      (change! (sk/replaced objs sel (sk/move (sk/picked objs sel) dx dy (sketch/page (size-now)) canvas/measure)) sel))))

(defn- btn [label title on-click & [m]]
  [:button (merge {:type "button" :title title :on-click (fn [_] (on-click))} m) label])

(defn- reshape!
  "Save ratio `r` and scale `s` for the sketch, in place of a size in
  pixels."
  [r s]
  (let [t (target (:id (pad)))]
    ;; the part zoomed to has the old proportions
    (patch! {:view nil})
    (send! (cond-> [(editor/set-attr-op t "sketch-ratio" (ratio-edn r) false)
                    (editor/set-attr-op t "sketch-scale" (str ":" s) false)]
             (some? (:sketch-size (attrs-of @(state)))) (conj (editor/del-attr-op t "sketch-size"))))))

(defn- select-of [id title options chosen on-pick]
  (into [:select {:id id :title title
                  :on-change (fn [e] (on-pick (.. e -target -value)) (.blur (.-target e)))}]
        (mapv (fn [[v label]] [:option {:value v :selected (= v chosen)} label]) options)))

(defn- shape-selects
  "The selects of the sketch's proportions and of how large its node
  shows it. What the file has beyond those offered is offered too."
  [attrs]
  (let [r (sketch/ratio attrs)
        s (sketch/scale attrs)
        text (fn [[w h]] (str w ":" h))
        ratios (mapv text sketch/RATIOS)
        ratios (if (.includes ratios (text r)) ratios (into [(text r)] ratios))
        [w h] (sketch/size attrs)
        scales (mapv (fn [[n]] [n n]) sketch/SCALES)]
    [:span {:class "sketch-group"}
     [:label "Ratio "
      (select-of "sketch-ratio" "The sketch's width to its height" (mapv (fn [t] [t t]) ratios) (text r)
                 (fn [v] (reshape! (mapv js/Number (.split v ":")) (or s (sketch/nearest-scale [w h])))))]
     [:label "In the node "
      (select-of "sketch-scale" "How large the node shows the sketch"
                 (if (some? s) scales (into [["" (str w " × " h " px")]] scales)) (or s "")
                 (fn [v] (when (not= v "") (reshape! r v))))]]))

(defn- sync! [text]
  (let [v (.trim text)
        id (:id (pad))
        now (or (:sync (attrs-of @(state))) "")]
    (cond
      (= v now) nil
      (= v "") (send! [(editor/del-attr-op (target id) "sync")])
      (sketch/sync-path? v) (send! [(editor/set-attr-op (target id) "sync" (pr-str v) false)])
      :else (patch! {:error "Sync needs a file name ending in .png or .svg."}))))

(defn- sync-field [attrs]
  (let [v (if (string? (:sync attrs)) (:sync attrs) "")]
    [:label "Sync to "
     ;; not controlled: a save landing mid-word must not take it back
     [:input {:id "sketch-sync" :key (str "sync " v) :type "text" :placeholder "img/sketch.png" :spellcheck "false"
              :title "A .png or .svg beside the graph, written again whenever the sketch changes; empty: none"
              :on-render (fn [{:keys [node lifecycle]}] (when (= lifecycle "mount") (set! (.-value node) v)))
              :on-change (fn [e] (sync! (.. e -target -value)))
              :on-keydown (fn [e] (when (= (.-key e) "Enter") (.blur (.-target e))))}]]))

(defn- tools-view [{:keys [tool color fill objs sel]} attrs]
  (let [os (sk/picked objs sel)
        none? (empty? os)
        colored (filterv (fn [o] (not= "image" (:shape o))) os)
        fillable (filterv (fn [o] (contains? #{"rect" "ellipse"} (:shape o))) os)
        ;; of several, what they share; "mixed" lights no button
        color (cond none? color
                    (empty? colored) nil
                    (every? (fn [o] (= (:color o) (:color (first colored)))) colored) (:color (first colored))
                    :else "mixed")
        fill (if none? fill (and (seq fillable) (every? (fn [o] (true? (:fill o))) fillable)))
        fill (boolean fill)]
    [:div {:class "sketch-tools" :role "toolbar" :aria-label "Sketch tools"}
     (into [:div {:class "sketch-group"}]
           (mapv (fn [[id label k]]
                   (btn label (str label " (" k ")") (fn [] (take-tool! id))
                        {:data-tool id :aria-pressed (str (= id tool)) :class (when (= id tool) "on")}))
                 TOOLS))
     (into [:div {:class "sketch-group"}
            (btn "Auto" "The theme's text color" (fn [] (restyle! {:color nil} (fn [o] (dissoc o :color))))
                 {:aria-pressed (str (nil? color)) :class (when (nil? color) "on")})]
           (conj (mapv (fn [[nm c]]
                         [:button {:type "button" :title nm :aria-label nm :aria-pressed (str (= c color))
                                   :class (str "swatch" (when (= c color) " on")) :style {:background c}
                                   :on-click (fn [_] (restyle! {:color c} (fn [o] (if (= "image" (:shape o)) o (assoc o :color c)))))}])
                       COLORS)
                 (btn "Fill" "Fill rectangles and ellipses" (fn [] (restyle! {:fill (not fill)}
                                                                             (fn [o] (cond fill (dissoc o :fill)
                                                                                           (contains? #{"rect" "ellipse"} (:shape o)) (assoc o :fill true)
                                                                                           :else o))))
                      {:aria-pressed (str fill) :class (when fill "on")})))
     [:div {:class "sketch-group"}
      (btn "Duplicate" "Duplicate (d)" duplicate! {:disabled none?})
      (btn "To front" "To the front (])" to-front! {:disabled none?})
      (btn "To back" "To the back ([)" to-back! {:disabled none?})
      (btn "Delete" "Delete (Del)" remove! {:disabled none?})
      (btn "Undo" "Undo (Ctrl+Z)" undo!)]
     [:div {:class "sketch-group"} (shape-selects attrs) (sync-field attrs)]]))

(defn- zoom-view [{:keys [view]}]
  (let [pct (if (some? view) (js/Math.round (* 100 (/ (:w (whole-area)) (:w view)))) 100)]
    [:span {:class "sketch-group"}
     (btn "−" "Zoom out (-)" (fn [] (zoom! (/ 1 1.5) nil)) {:aria-label "Zoom out" :disabled (nil? view)})
     (btn (str pct "%") "Show all of it (0)" (fn [] (patch! {:view nil})) {:id "sketch-zoom" :disabled (nil? view)})
     (btn "+" "Zoom in (+)" (fn [] (zoom! 1.5 nil)) {:aria-label "Zoom in"})]))

(defn view
  "The editor open over the page, state `st`."
  [st]
  (let [{:keys [id ro error tool files typing grab] :as p} (:sketch st)
        attrs (attrs-of st)
        area (area-now)
        ratio (/ (:w area) (:h area))
        own (str "node " (pr-str id) ": ")
        notes (filterv (fn [w] (.startsWith w own)) (or (:warnings (:graph st)) []))]
    [:div {:id "sketch" :on-click (fn [e] (.stopPropagation e))
           :on-pointerdown (fn [e] (when (identical? (.-target e) (.-currentTarget e)) (close!)))}
     [:div {:class "sketch-box" :role "dialog" :aria-modal "true" :aria-label (str "Sketch of " id) :tabindex "-1"
            :on-render (fn [{:keys [node lifecycle]}] (when (= lifecycle "mount") (.focus node)))}
      [:div {:class "player-bar"}
       [:span {:class "player-name"} (str (or (:name (node-of st)) id) (if ro " — view only" ""))]
       (zoom-view p)
       (btn "×" "Close (Esc)" close! {:id "sketch-close" :class "box-close" :aria-label "Close"})]
      (when-not ro (tools-view p attrs))
      (when (or (some? error) (seq notes))
        [:p {:class "sketch-note" :role "status"} (or error (.join (mapv (fn [w] (.slice w (.-length own))) notes) "\n"))])
      [:div {:class "sketch-stage" :style {:width (str "min(88vw, calc(" (* 70 ratio) "vh))") :aspect-ratio (str ratio)}}
       [:canvas {:id "sketch-canvas" :class (str "tool-" tool (when ro " ro") (when grab " grab"))
                 :on-render (fn [{:keys [lifecycle]}] (when (not= lifecycle "unmount") (paint!)))
                 :on-pointerdown press! :on-pointermove drag! :on-pointerup release! :on-pointercancel cancel-gesture!
                 :on-wheel wheel!
                 ;; a middle press would start the browser's own scrolling
                 :on-mousedown (fn [e] (when (= 1 (.-button e)) (.preventDefault e)))
                 :on-dblclick enter-text!}]
       (when (some? typing) (typing-view p area))
       (when (some? files) (pictures-view p))]]]))

(defn key!
  "A key pressed while the editor is open; it has them all."
  [e]
  (let [{:keys [ro files sel tool]} (pad)
        k (.-key e)
        tag (.-tagName (or (.-activeElement js/document) {}))
        field? (or (= tag "INPUT") (= tag "SELECT") (= tag "TEXTAREA"))
        ctrl? (or (.-ctrlKey e) (.-metaKey e))
        step (if (.-shiftKey e) 10 1)
        does (fn [f] (.preventDefault e) (f))]
    (cond
      (= k "Escape") (cond (some? files) (patch! {:files nil :tool "select"})
                           field? (.blur (.-activeElement js/document))
                           (some? @gesture) (cancel-gesture!)
                           (or (seq sel) (not= tool "select")) (patch! {:sel [] :tool "select"})
                           :else (close!))
      field? nil
      (and (or ctrl? (.-altKey e)) ro) nil
      ;; Space on a button reached by the keyboard presses it
      (and (= k " ") (not (and (= tag "BUTTON") (.matches (.-activeElement js/document) ":focus-visible"))))
      (does (fn [] (when-not (:grab (pad)) (patch! {:grab true}))))
      (and (not ctrl?) (or (= k "+") (= k "="))) (does (fn [] (zoom! 1.5 nil)))
      (and (not ctrl?) (= k "-")) (does (fn [] (zoom! (/ 1 1.5) nil)))
      (and (not ctrl?) (= k "0")) (does (fn [] (patch! {:view nil})))
      ro nil
      (and ctrl? (= (.toLowerCase k) "z")) (does undo!)
      ctrl? nil
      (or (= k "Delete") (= k "Backspace")) (does remove!)
      (= k "ArrowLeft") (does (fn [] (nudge! (- step) 0)))
      (= k "ArrowRight") (does (fn [] (nudge! step 0)))
      (= k "ArrowUp") (does (fn [] (nudge! 0 (- step))))
      (= k "ArrowDown") (does (fn [] (nudge! 0 step)))
      (.-altKey e) nil
      (= k "d") (does duplicate!)
      (= k "]") (does to-front!)
      (= k "[") (does to-back!)
      :else (when-let [tool (some (fn [[id _ key]] (when (= key k) id)) TOOLS)]
              (does (fn [] (take-tool! tool)))))))

;; also when the window loses the keyboard with Space held
(doseq [t ["keyup" "blur"]]
  (js/window.addEventListener t (fn [e] (when (and (some? @env) (:grab (or (pad) {})) (or (= t "blur") (= (.-key e) " ")))
                                          (patch! {:grab false})))))

(js/window.addEventListener "resize" (fn [_] (when (and (some? @env) (some? (pad))) (paint!))))
