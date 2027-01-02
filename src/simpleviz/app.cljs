(ns simpleviz.app
  (:require ["reagami" :refer [render]]
            [simpleviz.colors :as colors]
            [simpleviz.format :as format]
            [simpleviz.transform :refer [to-elk elk-fingerprint layout-positions seed-layout seedable?
                                         rename-layout-ids diff-glyphs]]
            [simpleviz.prune :refer [collapse-boxes collapse-scene]]
            [simpleviz.scene :as scene]
            [simpleviz.hit :as hit]
            [simpleviz.canvas :as canvas]
            [simpleviz.png :as png]
            [simpleviz.editor :as editor]
            [simpleviz.markdown :as markdown]
            [simpleviz.mdsource :as mdsource]
            [simpleviz.sketchpad :as sketchpad]
            [simpleviz.slides :as slides]
            [simpleviz.vim :as vim]
            [simpleviz.manual :as manual]
            [mdlinks :as mdlinks]
            [paths :as paths]
            [sketch :as sketch]
            [themes :as themes]))

(def app-el (js/document.getElementById "app"))

;; your choices (theme, vi mode) live on the server (/api/prefs), the same
;; for every port — localStorage is per origin, and the port is random
(defn- save-pref!
  "Store your choices, {:theme v} or {:vi v} (\"\" forgets one); a
  failed save only means the choice doesn't outlive the page."
  [m]
  (-> (js/fetch "api/prefs" {:method "POST"
                              :headers {"Content-Type" "application/json"}
                              :body (js/JSON.stringify m)})
      (.then (fn [resp] (.text resp)))
      (.catch (fn [_] nil))))

(def ^:private per-file
  "The state that belongs to the file shown, as it starts: load-nav!
  restores it on every navigation."
  {:nav-error nil :error nil :notice nil :dismissed-error nil :dismissed-warnings nil
   :graph nil :scene nil :layout nil
   ;; a layout still running for the file left is not this file's
   :layouting false
   ;; the layout drawn: :layout placed by hand (manual/place) in a manual
   ;; file; :arrange — dragging moves nodes and boxes (the ✥ button)
   :placed nil :arrange false
   :selected nil :editing nil :edit-error nil :pick nil :pick-hint nil
   :chord nil :id-entry nil :focus-center true
   ;; select mode (s s, s a, s r): {:ids the scene ids of the nodes and
   ;; boxes selected, :rect true while the next drag spans a rectangle}
   :multi nil
   ;; the video playing over the page (play!), root-relative; nil: none
   :player nil
   ;; the sketch open over the page (sketchpad), nil: none
   :sketch nil
   :collapsed-boxes #{} :export-menu false
   ;; a link of the md page to a graph not there yet (offer-side!):
   ;; {:path :compare :files :truncated :query :busy :error}, shown beside the page
   :side-choose nil
   ;; the fork suffix the graph shown is compared under by its own (an md
   ;; link's ?compare=, the URL's compare), nil for the server's default
   :compare nil
   ;; the file's :steps: :states its graphs, the file as written first,
   ;; :steps their {:name :edits (text)}, :step the one shown (0: the
   ;; file as written); :step-edit {:text} while its edits are edited,
   ;; :step-name the step's name while it is
   :states nil :steps [] :step 0 :step-edit nil :step-name nil
   ;; the step the one shown is compared with (old → shown), nil when not
   :step-compare nil
   ;; {:step} a slide's >> asked for (its ?step=, nil for the file as
   ;; written) while the graph loads: the load shows that step
   :pending-step nil
   ;; why the step a slide's >> asked for can't show, nil when it can
   :step-error nil})

(def state (atom (merge per-file
                 {:colors nil :collapsed false
                  :diff-cursors {}
                  :edit-target "new"
                  ;; a URL naming an element (focus=n:api) selects and centers it
                  :pending-focus (:focus (editor/parse-nav js/location.search))
                  :flash nil
                  :help false :disconnected false
                  ;; the open :md-ref doc (open-md!), nil when the panel is closed
                  :md nil
                  ;; the graph an md page shows beside it (open-side!), root-relative
                  :side nil
                  ;; the md page presented (show-slide!): {:slide i :dest its >> target
                  ;; :compare its compare :side what shows beside it when that is
                  ;; no graph}, nil when not
                  :present nil
                  ;; the answers to the questions of the deck presented
                  ;; (load-answers!), name -> {:answer :num}; why the
                  ;; answers file could not be read; and the answers not
                  ;; written to it yet, name -> why (post-answer!)
                  :answers {} :answer-error nil :unsaved {}
                  ;; the deck laid out for its PDF (pdf-export): what each
                  ;; slide's >> shows beside it, nil for none; nil when not
                  :print nil
                  :nav (editor/parse-nav js/location.search) :nav-error nil
                  ;; your theme (#115), for files without :theme (load-prefs!)
                  :theme-pref nil
                  ;; vi mode in the doc's text (toggle-vi!), and its state
                  :vi-pref false
                  :vim (vim/init)
                  ;; light or dark as the OS has it, when you chose none
                  :theme (if (.-matches (js/window.matchMedia "(prefers-color-scheme: dark)"))
                           "dark"
                           "light")})))

(defn- render-error [st msg]
  (assoc st (if (some? (:scene st)) :notice :error) (str "Render error: " msg)))

;; the worker lays out one graph at a time, in order; a run waiting for
;; it that a newer run overtook meanwhile never reaches it, so edits
;; arriving faster than a big graph lays out queue no backlog of layouts
;; no one will see
(def ^:private elk-tail (atom (js/Promise.resolve nil)))
(def ^:private superseded (js/Error. "superseded by a newer layout"))

;; the layout worker failed (its script missing, say): it answers no
;; layout then — not the one in flight (elkjs' promise would never
;; settle, so elk-running rejects it), nor any later one
(def ^:private elk-failed (atom nil))
;; rejects the one layout in the worker (the queue runs one at a time)
(def ^:private elk-running (atom nil))

;; ELK lays out in a Web Worker, so the page stays live while a big graph
;; does: the page holds elkjs' API only, the engine ships in the worker
(def ^:private elk
  (js/ELK. {:workerUrl "vendor/elk-worker.min.js"
            ;; to-elk only ever asks for layered
            :algorithms ["layered"]
            :workerFactory
            (fn [url]
              (doto (js/Worker. url)
                (.addEventListener "error"
                                   (fn [_]
                                     (reset! elk-failed (js/Error. "the layout worker failed"))
                                     (when-let [reject @elk-running] (reject @elk-failed))))))}))

(defn- elk-layout
  "ELK's layout of `g`, a promise: rejected with `superseded` when
  `live?` no longer holds once the worker is free, and once the worker
  failed."
  [g live?]
  (let [p (.then @elk-tail
                 (fn [_]
                   (cond (some? @elk-failed) (js/Promise.reject @elk-failed)
                         (live?) (js/Promise.
                                  (fn [res rej]
                                    (reset! elk-running rej)
                                    (.then (.layout elk g) res rej)))
                         :else (js/Promise.reject superseded))))]
    ;; settled either way, the queue's tail is nil: it holds no layout
    (reset! elk-tail (.then p (fn [_] (reset! elk-running nil)) (fn [_] (reset! elk-running nil))))
    p))
(def last-mtime (atom nil))

;; the root file's root-relative name (/api/root), asked once
(def ^:private root-path (atom nil))

;; the query string of what the page shows: back/forward re-push it when
;; leaving would lose unsaved doc text
(def ^:private shown-query (atom ""))

(defn- page?
  "Is the md page showing (not a graph, not just the docked panel)?"
  [st]
  (= true (:page (:md st))))

(defn- split?
  "Does the md page show a graph beside it, or the choice of how a
  missing one starts?"
  [st]
  (and (page? st) (or (some? (:side st)) (some? (:side-choose st)))))

(defn- presenting?
  "Is the md page being presented?"
  [st]
  (and (page? st) (some? (:present st))))

;; the slides of the last text parsed: views ask on every render
(def ^:private deck-cache (atom {:text nil :slides []}))

(defn- deck
  "The slides of the md page's text."
  [st]
  (let [text (:text (:md st))
        hit @deck-cache]
    (if (= text (:text hit))
      (:slides hit)
      (let [ds (slides/slides text)]
        (reset! deck-cache {:text text :slides ds})
        ds))))

(defn- graph-shown?
  "Is a graph on screen: the page's own, or the one beside an md page?"
  [st]
  (or (not (page? st)) (some? (:side st))))

(defn- graph-file
  "The root-relative path of the graph shown, nil for the root: the side
  graph on an md page, else the navigation's file."
  [st]
  (if (page? st) (:side st) (:file (:nav st))))

(defn- current-path
  "The root-relative path of the file the page shows: the md page's,
  else the graph's."
  [st]
  (if (page? st) (:path (:md st)) (:path (:graph st))))

(defn- shown-path
  "The root-relative path navigation state `nav` names: its file, else
  the root's (nil until /api/root has answered)."
  [nav]
  (or (:file nav) @root-path))

(defn- file-query
  "\"?file=<rel>\" for the graph the page is showing, \"\" for the root —
  with \"compare=<suffix>\" when it is compared by its own."
  []
  (let [st @state
        f (graph-file st)
        c (:compare st)]
    (editor/with-compare (if (some? f) (str "?file=" (js/encodeURIComponent f)) "") c)))

(defn- on-select
  "Select one element (nil: none); selecting one ends select mode."
  [payload]
  (swap! state (fn [st] (assoc st :selected payload :editing nil :id-entry nil :chord nil :nav-error nil
                               :multi (when (nil? payload) (:multi st))))))

(defn- start-pick! [pick hint]
  (swap! state assoc :pick pick :pick-hint hint :chord nil))

(defn- cancel-pick! []
  (swap! state assoc :pick nil :pick-hint nil))

(defn- start-id-entry!
  "Open the name prompt for creating a `for-kind`; `extra` carries what
  creation-ops needs beyond the name (:parent, :direction)."
  [for-kind extra]
  (swap! state assoc :id-entry (merge {:for for-kind :text ""} extra)))

(defn- cancel-id-entry! []
  (swap! state assoc :id-entry nil))

(declare effective-theme sketch-editable? play! player-view open-sketch! relayout! json-of post-json post-edit! convert-kind! delete! current-edit-target-editable? follow-ref! navigate! run-chord-action!
         open-md! save-md! close-md! open-page! root-path! load-nav!
         save-if-dirty! save-before-leaving! follow-link! sync-gutter-scroll!
         follow-to! close-side! start-side! focus-md-start! show-slide! leave-present! pick! submit!
         enter-select! select-all! copy-selected! delete-selected! paste!)

;; layouts per collapsed-set, so expanding (or re-collapsing a seen
;; combination) is instant instead of a multi-second ELK run; demoted
;; (not cleared) on file reload — see demote-layout-cache!
(def ^:private layout-cache (js/Map.))

;; bumped on every fresh graph from the server (and every clean
;; relayout!); an async relayout captures it at start and discards its
;; result (no state apply, no cache write) if a reload superseded it
;; mid-flight — otherwise a slow pre-edit ELK run resolving after an
;; instant fingerprint-reuse
;; relayout would overwrite the fresh scene and poison the cache
(def ^:private graph-gen (atom 0))
;; bumped by every relayout!: with ELK in a worker the page stays live
;; while it lays out, so a box toggle or a reload can start a run while
;; another is in flight — only the newest shows and settles the
;; indicator (editor/layout-landing)
(def ^:private layout-seq (atom 0))
;; bumped by every change of what is beside the md page (and every
;; navigation), so a graph choice answered late drops what it brings
(def ^:private side-gen (atom 0))

;; bumped by every slide change and navigation: what a slide's >> loads
;; after the next slide (or another page) came is dropped
(def ^:private present-gen (atom 0))

(defn- cache-key
  "Layouts are cached per collapsed-set: \"a|b\"."
  [collapsed]
  (.join (.sort (js/Array.from collapsed)) "|"))

(defn- demote-layout-cache!
  "The file changed: cached colors/scenes are stale, but each layout
  stays reusable — relayout! skips the ELK run when the new structural
  fingerprint still matches (an attribute-only edit) and otherwise
  seeds the next run from it. Keep only fingerprint + layout per entry;
  dropping :scene routes the next relayout! through the rebuild path.
  An entry that is still demoted from the previous file version was
  never revisited in a whole version — delete it, so stale layouts are
  retained for at most one version window. The current collapsed-set's
  entry is exempt: it is the seed of the relayout this reload triggers,
  possibly still demoted only because the previous one is in flight."
  []
  (let [current (cache-key (:collapsed-boxes @state))]
    (doseq [k (js/Array.from (.keys layout-cache))]
      (let [e (.get layout-cache k)]
        (cond (some? (:scene e))
              (.set layout-cache k {:fingerprint (:fingerprint e)
                                    :layout (:layout e)})
              (not= k current)
              (.delete layout-cache k))))))

;; ---- steps: the states of a graph (:steps in its file) ----

;; the layout caches of the steps not shown, step -> its layout-cache
;; (layout-cache holds the shown step's); stale with every reload
(def ^:private step-caches (js/Map.))

;; the scene shown when the step changed: the next scene shown animates
;; from it
(def ^:private tween-from (atom nil))

(defn- with-boxes-by-name [g]
  (assoc g :boxes-by-name (let [o {}] (doseq [b (:boxes g)] (assoc! o (:name b) b)) o)))

(defn- graph-states
  "The graphs of /api/graph payload `raw`, one per state: raw itself,
  then each step's, with raw's file-level keys (path, editable,
  warnings)."
  [raw]
  (let [base (with-boxes-by-name (dissoc raw :steps))]
    (into [base] (map (fn [s] (with-boxes-by-name (assoc (merge base (:graph s)) :warnings (:warnings base))))
                      (or (:steps raw) [])))))

(defn- view-key
  "What the layout caches of a step view are kept under: the step shown,
  \"c>k\" while step k is compared with step c."
  [k c]
  (if (some? c) (str c ">" k) (str k)))

(defn- file-url
  "Where the page loads the served folder's file at root-relative `path`."
  [path]
  (str "api/file?path=" (js/encodeURIComponent path)))

;; the node pictures loaded, "path version" -> a promise of {:img :w :h},
;; nil for one the browser can't show
(def ^:private pictures (js/Map.))

(defn- ^:async load-picture!
  "The picture at root-relative `path` as {:img :w :h}, its own size —
  its src a data: URL, so an exported SVG holds the picture itself; nil
  when it can't be loaded or shown."
  [path]
  (try
    (let [resp (js-await (js/fetch (file-url path)))
          _ (when-not (.-ok resp) (throw (js/Error. (str path " not loaded"))))
          blob (js-await (.blob resp))
          url (js-await (js/Promise. (fn [ok fail]
                                       (let [r (js/FileReader.)]
                                         (set! (.-onload r) (fn [_] (ok (.-result r))))
                                         (set! (.-onerror r) (fn [_] (fail (.-error r))))
                                         (.readAsDataURL r blob)))))
          img (js/Image.)]
      (set! (.-src img) url)
      (js-await (.decode img))
      ;; an SVG may name no size of its own
      {:img img :w (if (pos? (.-naturalWidth img)) (.-naturalWidth img) 150)
       :h (if (pos? (.-naturalHeight img)) (.-naturalHeight img) 150)})
    (catch :default _ nil)))

(defn- ^:async with-pictures!
  "Graph payload `raw` (api/graph) with the pictures of its nodes and
  their sketches, its steps' too, loaded into :picture and :pictures before anything is laid out: a
  picture's size is the node's. One that won't load leaves its node
  without, and a warning."
  [raw]
  (let [nodes (mapcat (fn [g] (js/Object.values (or (:nodes g) {})))
                      (into [raw] (map :graph (or (:steps raw) []))))
        ;; where each goes: [the map holding it, its key there, its
        ;; node, what the file calls it]
        places (vec (mapcat (fn [n]
                              (into (if (some? (:picture n))
                                      [[n "picture" n (str ":image " (pr-str (:image (:attrs n))))]]
                                      [])
                                    (mapv (fn [src] [(:pictures n) src n (str ":sketch picture " (pr-str src))])
                                          (js/Object.keys (or (:pictures n) {})))))
                            nodes))
        failed (js/Set.)]
    (when (> (.-size pictures) 500) (.clear pictures))
    (js-await
     (js/Promise.all
      (mapv (fn [[holder slot n what]]
              (let [{:keys [path v]} (get holder slot)
                    k (str path " " v)]
                (when-not (.has pictures k) (.set pictures k (load-picture! path)))
                (.then (.get pictures k)
                       (fn [pic]
                         (if (some? pic)
                           (assoc! holder slot pic)
                           ;; not kept: the next load of the graph tries again
                           (do (.delete pictures k)
                               (assoc! holder slot nil)
                               (.add failed (str "node \"" (:id n) "\": " what
                                                 " is not a picture the browser shows"))))))))
            places)))
    (when (pos? (.-size failed))
      (assoc! raw :warnings (into (vec (or (:warnings raw) [])) (js/Array.from failed))))
    raw))

(defn- ^:async step-graph
  "The graph of step k of `states`, or, with step `c`, the comparison of
  step c (old) with step k (new) — read-only, asked of the server:
  {:error ..} when it can't."
  [states k c]
  (if (nil? c)
    (nth states k)
    (let [q (file-query)
          url (str "api/graph" q (if (= q "") "?" "&") "steps=" c "," k)
          raw (js-await (json-of (js/fetch url) "not connected"))]
      (if (some? (:error raw)) raw (with-boxes-by-name (js-await (with-pictures! raw)))))))

;; counts the views asked for: only the last one asked lands
(def ^:private view-gen (atom 0))

(defn- ^:async show-view!
  "Show state k of the graph (0: the file as written), compared with
  state c when c is not nil, animated from what is shown. A view shown
  the first time is laid out seeded from the shown one, so what stays
  stays where it was; it keeps its layout until the file changes."
  [k c]
  (let [st @state
        n (count (or (:states st) []))
        k (max 0 (min k (dec n)))
        c (when (some? c) (max 0 (min c (dec n))))
        from (view-key (:step st) (:step-compare st))
        to (view-key k c)
        gen (swap! view-gen inc)]
    (when (and (> n 1) (not= from to))
      (let [g (js-await (step-graph (:states st) k c))]
        (cond
          ;; another step showed, or was asked for, meanwhile
          (or (not= gen @view-gen)
              (not= from (view-key (:step @state) (:step-compare @state)))) nil
          (some? (:error g)) (swap! state assoc :edit-error (str "comparing steps: " (:error g)))
          :else
          (let [st @state
                ck (cache-key (:collapsed-boxes st))
                shown (.get layout-cache ck)]
            ;; a layout still running for the view left lands nowhere
            (swap! graph-gen inc)
            (.set step-caches from (js/Map. layout-cache))
            (.clear layout-cache)
            (if-let [saved (.get step-caches to)]
              (doseq [[key e] (js/Array.from (.entries saved))] (.set layout-cache key e))
              (when (some? (:layout shown))
                (.set layout-cache ck {:layout (:layout shown)})))
            (reset! tween-from (:scene st))
            (swap! state assoc :step k :step-compare c :graph g :step-edit nil :step-name nil :selected nil)
            (relayout!)))))))

(defn- show-step!
  "Show state k — still compared with the same step, while comparing."
  [k]
  (show-view! k (:step-compare @state)))

(defn- compare-steps!
  "Compare the step shown with step c (old → shown); nil stops."
  [c]
  (show-view! (:step @state) c))

(defn- ^:async apply-step!
  "Show what a slide's ?step= `step` names of the graph shown
  (editor/step-view; nil: the file as written), animated — or, while the
  graph still loads, once it is there. One it can't show shows the file
  as written and says why."
  [step]
  (let [st @state]
    (if (nil? (:states st))
      (swap! state assoc :pending-step {:step step})
      (let [v (editor/step-view (mapv :name (:steps st)) step (:compare st))]
        (swap! state assoc :step-error (when (some? (:error v)) (str (graph-file st) (:error v))))
        (js-await (show-view! (or (:step v) 0) (:compare v)))))))

;; the box being collapsed/expanded and where its top-right corner (the
;; hide-button's anchor) was on screen: when the new layout lands, the
;; view pans so the corner — and the button — stays put
(def ^:private pinned-box (atom nil))

(defn- box-item [sc id]
  (some (fn [it] (when (and (= (:kind it) "box") (= (:id it) id)) it))
        (or (:items sc) [])))

(defn- pin-box! [box-name]
  (let [id (str "b:" box-name)
        it (box-item (:scene @state) id)]
    (reset! pinned-box
            (when (some? it)
              (assoc (canvas/to-screen (+ (:x it) (:w it)) (:y it)) :id id)))))

(defn- keep-pinned!
  "Pan so the pinned box's top-right corner in the freshly applied scene
  sc sits where it was on screen before the toggle; then drop the pin."
  [sc]
  (when-let [{:keys [id x y]} @pinned-box]
    (reset! pinned-box nil)
    (when-let [it (box-item sc id)]
      (canvas/pin! (+ (:x it) (:w it)) (:y it) x y))))

(defn- collapse-box! [box-name]
  (pin-box! box-name)
  (swap! state (fn [st]
                 (let [collapsed (conj (:collapsed-boxes st) box-name)]
                   (assoc st
                          :collapsed-boxes collapsed
                          :selected nil
                          :diff-cursors {}
                          ;; instant feedback: empty the shell right away
                          ;; (boundary edges snap to it on the re-layout)
                          :scene (if (some? (:scene st))
                                   (collapse-scene (:scene st) (:graph st) collapsed)
                                   (:scene st))))))
  (relayout!))

(defn- expand-box! [box-name]
  (pin-box! box-name)
  (swap! state (fn [st] (assoc st :collapsed-boxes (disj (:collapsed-boxes st) box-name)
                               :selected nil)))
  (relayout!))

(defn- toggle-collapse! [box-name]
  (if (contains? (:collapsed-boxes @state) box-name)
    (expand-box! box-name)
    (collapse-box! box-name)))

(defn- yield-paint!
  "Resolves after the browser painted the current DOM/canvas state —
  lets the pruned scene and indicator show before the ELK input is built."
  []
  (js/Promise. (fn [res]
                 (js/requestAnimationFrame
                  (fn [_] (js/setTimeout res 0))))))

(defn- collapsed-view [st]
  (let [collapsed (:collapsed-boxes st)]
    (when (pos? (.-size collapsed))
      [:aside {:id "collapsed-panel"}
       [:div {:class "cp-header"}
        (str "Collapsed boxes (" (.-size collapsed) ")")]
       (into [:div {:class "cp-list"}]
             (mapv (fn [b]
                     (let [box (get (:boxes-by-name (:graph st)) b)
                           color (canvas/box-border
                                  (when (and (some? box) (pos? (.-length (:type box))))
                                    (get (:box (:colors st)) (:type box))))]
                       [:button {:key b :class "cp-row" :type "button"
                                 :title "Expand this box"
                                 :on-click (fn [e]
                                             (.stopPropagation e)
                                             (expand-box! b))}
                        [:span {:class "cp-dot" :style {:background color}}]
                        [:span {:class "cp-name"} (or (:label box) b)]
                        [:span {:class "cp-plus"} "+"]]))
                   (vec (sort (js/Array.from collapsed)))))])))

(defn- fmt-val [v]
  (cond (nil? v) "—"
        (string? v) v
        :else (js/JSON.stringify v)))

(defn- autosize!
  "Grow a textarea to fit its content (and shrink back), so a value
  edits as one line when short and as many as it needs when long."
  [el]
  (set! (.. el -style -height) "auto")
  (set! (.. el -style -height) (str (.-scrollHeight el) "px")))

(declare rename!)

(defn- edit-field
  "The inline textarea for the :editing field k: Enter commits its text
  through commit!, Shift+Enter inserts a line break (never for a
  single-line field), Escape cancels, and blur commits only while this
  field is still the one being edited (see editor/blur-text)."
  [k editing commit! single-line?]
  [:textarea
   {:value (:text editing) :class "attr-edit" :rows 1
    ;; reagami >= 0.2.41 passes the hook a single map, not positional args
    :on-render (fn [{:keys [node lifecycle]}]
                 (autosize! node)
                 (when (= lifecycle "mount")
                   (.focus node)
                   (let [n (.-length (.-value node))]
                     (.setSelectionRange node n n))))
    :on-input (fn [e] (swap! state assoc-in [:editing :text] (.. e -target -value)))
    :on-keydown (fn [e]
                  (cond
                    (and (= (.-key e) "Enter") (or single-line? (not (.-shiftKey e))))
                    (do (.preventDefault e)
                        (commit! (:text (:editing @state))))

                    (= (.-key e) "Escape")
                    (swap! state assoc :editing nil)))
    :on-blur (fn [_] (when-let [text (editor/blur-text (:editing @state) k)]
                      (commit! text)))}])

(defn- start-editing! [k text]
  (swap! state assoc :editing {:attr k :text text}))

(defn- commit-attr!
  "Set attribute k of the selection to text. Setting :name on a node or
  box also renames it to the id the name derives (editor/derived-id),
  in the same batch, so a collision rejects both. `reopen?`: on failure
  reopen the field with the rejected text (inline edits; the add row
  keeps its own inputs instead)."
  [sel tgt k text scalar reopen?]
  (let [op (editor/set-attr-op tgt k text scalar)
        to (when (= k "name") (editor/derived-id tgt text))]
    (if (some? to)
      (rename! sel tgt to (cond-> {:ops [op]} reopen? (assoc :field k :text text)))
      (post-edit! [op]))))

(defn- attr-edit-row [sel tgt k v scalar editing]
  [:dd {:key (str "d" k) :class "attr-row"}
   (if (= k (:attr editing))
     (edit-field k editing (fn [text] (commit-attr! sel tgt k text scalar true)) false)
     [:span {:on-click (fn [_] (start-editing! k (editor/value->edn-text v)))}
      [:span {:class "attr-val"} (format/value->hiccup v)]
      [:button {:class "attr-btn" :type "button" :title "Edit value"
                :on-click (fn [e]
                            (.stopPropagation e)
                            (start-editing! k (editor/value->edn-text v)))}
       "✎"]
      [:button {:class "attr-btn attr-del" :type "button" :title "Delete attribute"
                :on-click (fn [e] (.stopPropagation e) (post-edit! [(editor/del-attr-op tgt k)]))}
       "×"]])])

;; :editing key of the id row — `$` is outside the attribute-name
;; alphabet, so no real attribute can collide with it
(def ^:private ID-FIELD "$id")

(defn- id-edit-row
  "The selected node's or box's id, editable inline like a value but
  single-line and without delete; a commit renames the element."
  [sel tgt editing]
  (let [id (:id tgt)]
    [:dd {:key "d$id" :class "attr-row"}
     (if (= ID-FIELD (:attr editing))
       (edit-field ID-FIELD editing (fn [text] (rename! sel tgt text nil)) true)
       [:span {:on-click (fn [_] (start-editing! ID-FIELD id))}
        [:span {:class "attr-val"} id]
        [:button {:class "attr-btn" :type "button" :title "Rename (updates every reference)"
                  :on-click (fn [e] (.stopPropagation e) (start-editing! ID-FIELD id))}
         "✎"]])]))

(defn- ^:async submit-attr-add! [sel tgt]
  (let [key-text (.trim (.-value (js/document.getElementById "attr-add-key")))
        val-text (.-value (js/document.getElementById "attr-add-val"))]
    (when (pos? (.-length key-text))
      (js-await (commit-attr! sel tgt key-text val-text true false))
      ;; the inputs are uncontrolled, so a re-render leaves their text in
      ;; place — clear them once the attribute landed, ready for the next
      (when (nil? (:edit-error @state))
        (when-let [key-el (js/document.getElementById "attr-add-key")]
          (set! (.-value key-el) "")
          (let [val-el (js/document.getElementById "attr-add-val")]
            (set! (.-value val-el) "")
            (autosize! val-el))
          (.focus key-el))))))

(defn- attr-add-row [sel tgt]
  [:div {:class "attr-add"}
   [:input {:id "attr-add-key" :class "attr-add-key" :type "text" :placeholder "key"
            :on-keydown (fn [e]
                          (when (= (.-key e) "Enter")
                            (.focus (js/document.getElementById "attr-add-val"))))}]
   ;; a textarea sized like the inline edit field, so a long or
   ;; multi-line value grows with its content instead of scrolling
   ;; inside one line; Shift+Enter inserts a line break
   [:textarea {:id "attr-add-val" :class "attr-edit attr-add-val" :rows 1 :placeholder "value"
               :on-render (fn [{:keys [node]}] (autosize! node))
               :on-input (fn [e] (autosize! (.-target e)))
               :on-keydown (fn [e]
                             (when (and (= (.-key e) "Enter") (not (.-shiftKey e)))
                               (.preventDefault e)
                               (submit-attr-add! sel tgt)))}]
   [:button {:class "attr-add-btn" :type "button" :title "Add attribute"
             :on-click (fn [e] (.stopPropagation e) (submit-attr-add! sel tgt))}
    "+"]])

(def ^:private direction-choices
  [["→" "->"] ["←" "<-"] ["↔" "<->"] ["—" "-"]])

(defn- key-hint
  "The chord that triggers a toolbar button, shown inside it."
  [chord]
  (when (some? chord) [:kbd {:class "key-hint"} chord]))

(defn- direction-btn [tgt current label dir]
  [:button {:key dir :type "button"
            :class (str "dir-btn" (if (= dir current) " active" ""))
            :on-click (fn [e] (.stopPropagation e) (post-edit! [(editor/direction-op tgt dir)]))}
   label (key-hint (editor/chord-for "edge" ["direction" dir]))])

(defn- absent-status
  "The compare status of the elements the file edited does not have:
  the old file lacks what was added, the new one what was removed."
  [st]
  (if (= "old" (:edit-target st)) "added" "removed"))

(defn- action-spec
  "What toolbar action `action` does for selection sel (tgt its op
  target): a pick mode to start, a name prompt to open, ops to post, a
  file to follow or a thunk to run; nil when it does nothing for sel.
  One table for the buttons and the chords, so both always agree."
  [sel tgt action]
  (let [id (:id tgt)
        pof (:parent-of (:graph @state))
        here (when (some? sel) (get pof (:elk-id sel)))]
    (if (vector? action)
      (case (first action)
        "retarget" (let [end (second action)]
                     {:label (str "change " end)
                      :pick {:mode "retarget" :edge id :end (editor/retarget-end sel end)}
                      :hint (str "click the new " end " node or box")})
        "follow-pair" (when-let [p (get (working-pairs sel) (second action))]
                        {:label "follow pair" :go-pair p})
        "direction" {:post [(editor/direction-op tgt (second action))]}
        nil)
      (case action
        "delete" {:run #(delete! tgt)}
        ;; the selection comes along — unless the file edited lacks it
        "select-mode" {:run #(enter-select! (if (hit/selectable? sel (absent-status @state)) #{(:elk-id sel)} #{})
                                            false)}
        "select-all" {:run select-all!}
        "select-rect" {:run #(enter-select! (or (:ids (:multi @state)) #{}) true)}
        ;; what acts on the selection waits for something selected
        ("copy" "cut" "delete-selected")
        (when (seq (:ids (:multi @state)))
          {:run (case action "copy" #(copy-selected! false) "cut" #(copy-selected! true) delete-selected!)})
        "paste" {:run #(paste! sel)}
        "rename" {:run #(start-editing! ID-FIELD id)}
        ;; only looked at in a comparison, so nothing to open without one
        "sketch" (when (or (some? (sketch/objects (or (:attrs sel) {}))) (sketch-editable? @state))
                   {:run #(open-sketch! id)})
        "to-box" {:run #(convert-kind! (str "b:" id) {:op "promote" :id id})}
        "to-node" {:run #(convert-kind! (str "n:" id) {:op "demote" :id id})}
        "add-edge" {:label "add edge" :pick {:mode "connect" :from id}
                    :hint "click the target node or box"}
        "add-to-box" {:label "add to box" :pick {:mode "into-box" :member id}
                      :hint "click the destination box"}
        "add-node-member" {:label "add node" :pick {:mode "box-take" :box id :want "node"}
                           :hint "click a node to add"}
        "add-box-member" {:label "add box" :pick {:mode "box-take" :box id :want "box"}
                          :hint "click a box to add"}
        "remove-node-member" {:label "remove node" :pick {:mode "box-drop" :box id}
                              :hint "click a node in this box to take it out"}
        "new-node" {:label "new node" :id-entry "node"}
        "new-connected-node" {:label "new node" :id-entry "connect"}
        "new-node-in-box" {:label "new node" :id-entry "inbox"}
        "new-box" {:label "wrap in box" :id-entry "newbox"}
        "new-free-box" {:label "new box" :id-entry "box"}
        "new-box-in-box" {:label "new box inside" :id-entry "box-inbox"}
        "new-sibling" {:label "new sibling node" :id-entry "sibling" :parent (or here nil)}
        "new-connected-here" {:label "new connected node, same box" :id-entry "connect-here" :parent (or here nil)}
        "new-incoming" {:label "new incoming node" :id-entry "incoming" :parent (or here nil)}
        "split-edge" {:label "split edge" :id-entry "split"
                      :parent (editor/split-parent pof id)
                      :direction (or (:direction (:attrs sel)) nil)}
        ;; only for a node inside a box: nil hides the button and the chord
        "remove-from-box" (when-let [parent (get (:parent-of (:graph @state)) (:elk-id sel))]
                            {:label "remove from box" :post (editor/box-remove-op parent id)})
        ;; only for a selection with a string :ref, when the server can
        ;; navigate (single-file or suffix compare: the payload has :path)
        "follow-ref" (when-let [r (editor/ref-of sel)]
                       (when (some? (:path (:graph @state)))
                         {:label "follow ref" :go r}))
        ;; only with exactly one pair to follow; several are picked in the inspector
        "follow-pair" (let [ps (working-pairs sel)]
                        (when (= 1 (count ps)) {:label "follow pair" :go-pair (first ps)}))
        ;; a node or box with a string :md-ref, where the server can
        ;; navigate (the payload has :path); a bad path explains itself
        ;; in a banner when clicked rather than hiding the button
        "open-md" (when (and (some? (editor/ref-of sel :md-ref))
                             (some? (:path (:graph @state))))
                    {:label "open md" :md true})
        nil))))

(defn- available?
  "Whether `action` does something for selection sel right now — what
  the toolbar and the pop-out offer, and what a chord may run."
  [sel tgt action]
  (some? (action-spec sel tgt action)))

(defn- start-action!
  "Do what the toolbar button for `action` does."
  [sel tgt action]
  (let [{:keys [pick hint id-entry post go go-pair md run] :as spec} (action-spec sel tgt action)]
    (cond
      (some? run) (run)
      (some? pick) (start-pick! pick hint)
      (some? id-entry) (start-id-entry! id-entry (select-keys spec [:parent :direction]))
      (some? post) (post-edit! post)
      (some? md) (open-md! sel)
      (some? go) (follow-ref! go)
      (some? go-pair) (follow-pair! go-pair))))

(defn- chord-kind
  "The kind the chords and the toolbar go by: \"select\" in select
  mode, else the selection's (nil for none)."
  [st]
  (if (some? (:multi st)) "select" (:kind (:selected st))))

(defn- avail-fn
  "available? for selection sel, as the one-argument predicate the
  chord menus take."
  [sel]
  (let [tgt (when (some? sel) (editor/target sel))]
    (fn [action] (available? sel tgt action))))

(defn- toolbar-items
  "The toolbar's buttons as chord items: one per first key, whose
  options pop out. Edge direction has its own row, so an edge's \"e\"
  group is left out."
  [st]
  (let [sel (:selected st)
        kind (chord-kind st)]
    (filterv (fn [it] (not (and (= kind "edge") (= "e" (first (:keys it))))))
             (editor/chord-menu kind [] (avail-fn sel) (working-pairs sel)))))

(defn- choose-item!
  "Act on a toolbar or pop-out item reached from the pending keys
  `path` (nil from the toolbar): run its chord, or open its group —
  closing it when it is already the open one."
  [path item]
  (let [ks (into (or path []) (:keys item))]
    (cond
      (some? (:action item)) (do (swap! state assoc :chord nil)
                                 (run-chord-action! (:selected @state) (:action item)))
      (= ks (:chord @state)) (swap! state assoc :chord nil)
      :else (swap! state assoc :chord ks))))

(defn- item-btn
  "A toolbar or pop-out button for chord item `it` below `path`."
  [path it]
  [:button {:class (if (contains? #{"delete" "delete-selected"} (:action it)) "action-delete" "action-pick") :type "button"
            :on-click (fn [e] (.stopPropagation e) (choose-item! path it))}
   (:label it) (key-hint (str (.join (:keys it) " ") (if (= true (:group it)) " ▸" "")))])

(defn- chord-popout
  "What the pending keys can become, as buttons — the keyboard and the
  mouse share it."
  [st]
  (let [sel (:selected st)
        path (:chord st)]
    [:div {:id "chord-popout"}
     [:div {:class "chord-path"} (.join path " ") " … — Esc cancels"]
     (into [:div {:class "chord-items"}]
           (mapv (fn [it] (item-btn path it))
                 (editor/chord-menu (chord-kind st) path (avail-fn sel) (working-pairs sel))))]))

(defn- submit-id-entry!
  "Create what the open prompt is for (editor/creation-ops); a name that
  yields no id keeps the prompt open."
  [tgt]
  (when-let [{:keys [ops focus]} (editor/creation-ops (:id-entry @state) tgt)]
    (post-edit! ops)
    (swap! state assoc :pending-focus focus :focus-center false :id-entry nil)))

(defn- id-entry-row [tgt entry]
  [:div {:class "id-entry"}
   [:input {:class "id-entry-input" :type "text" :value (:text entry)
            :placeholder (case (:for entry)
                           ("newbox" "box" "box-inbox") "new box name, or name::type"
                           "edge" "new edge name, or name::type (optional)"
                           "new node name, or name::type")
            :on-render (fn [{:keys [node lifecycle]}]
                         (when (= lifecycle "mount") (.focus node)))
            :on-input (fn [e] (swap! state assoc-in [:id-entry :text] (.. e -target -value)))
            :on-keydown (fn [e]
                          (case (.-key e)
                            "Enter" (submit-id-entry! tgt)
                            "Escape" (cancel-id-entry!)
                            nil))}]])

(defn- action-bar [st sel tgt]
  (into [:div {:class "details-actions"}]
        (concat
         (when (= (:kind sel) "edge")
           (let [current (or (:direction (:attrs sel)) "-")]
             [(into [:div {:class "dir-group"}]
                    (mapv (fn [[label dir]] (direction-btn tgt current label dir))
                          direction-choices))]))
         (mapv (fn [it] (item-btn nil it)) (toolbar-items st))
         (when-let [entry (:id-entry st)] [(id-entry-row tgt entry)]))))

(defn- pairs-view
  "The selection's pairs: → for those it declares, ← for those pointing
  at it; a broken one dimmed with its problem. Clicking a row follows it
  — unless `follow?` is false (presenting: following would leave)."
  [sel follow?]
  (let [ps (or (:pairs sel) [])
        numbered (> (count (working-pairs sel)) 1)
        num-of (fn [i] (inc (count (filter (fn [q] (nil? (:problem q))) (take i ps)))))]
    (when (pos? (.-length ps))
      (into [:div {:class "details-pairs"} [:div {:class "details-pairs-header"} "pairs"]]
            (vec (map-indexed
                  (fn [i p]
                    (let [in? (= (:dir p) "in")
                          label (str (if in? "← " "→ ") (:file p) "#" (:id p)
                                     (if in? " (points here)" ""))]
                      (cond
                        (some? (:problem p))
                        [:div {:class "pair-row broken" :title (:problem p)}
                         label [:div {:class "pair-problem"} (:problem p)]]
                        (not follow?)
                        [:div {:class "pair-row"} label]
                        :else
                        [:button {:class "pair-row" :type "button"
                                  :on-click (fn [e] (.stopPropagation e) (follow-pair! p))}
                         (when (and numbered (<= (num-of i) 9))
                           [:kbd {:class "pair-num" :title (str "f p " (num-of i))} (str (num-of i))])
                         label])))
                  ps))))))

(defn- sketch-count
  "A :sketch in a word: how many objects it holds."
  [v]
  (if (vector? v) (str (count v) (if (= 1 (count v)) " object" " objects")) "none"))

(defn- details-view [st]
  (let [sel (:selected st)
        editable (current-edit-target-editable? st)
        tgt (when editable (editor/target sel))
        editing (:editing st)]
    [:aside {:id "details"}
     [:button {:id "details-close" :type "button" :aria-label "Close details"
               :on-click (fn [e] (.stopPropagation e) (on-select nil))}
      "×"]
     [:h2 (:title sel)]
     [:div {:class "details-type"}
      (str (if (pos? (.-length (:subtitle sel)))
             (str "(" (:subtitle sel) ") — ")
             "")
           (:kind sel)
           (if (some? (:diff sel)) (str " — " (:diff sel)) ""))]
     (when (some? (:changed sel))
       [:div {:class "details-changes"}
        [:div {:class "details-changes-header"} "changes (old → new)"]
        (into [:dl]
              (mapcat (fn [[k v]]
                        [[:dt {:key (str "ct" k)} k]
                         [:dd {:key (str "cd" k)}
                          (if (and (= k "sketch") (or (vector? (:old v)) (vector? (:new v))))
                           (str (sketch-count (:old v)) " → " (sketch-count (:new v)))
                           (str (fmt-val (:old v)) " → " (fmt-val (:new v))))]])
                      (js/Object.entries (:changed sel))))])
     (pairs-view sel (not (presenting? st)))
     (into [:dl]
           (concat
            (when (not= (:kind sel) "edge")
              [[:dt {:key "t$id"} "id"]
               (if editable
                 (id-edit-row sel tgt editing)
                 [:dd {:key "d$id"} (.slice (:elk-id sel) 2)])])
            (when (and (= (:kind sel) "node") (some? (sketch/objects (or (:attrs sel) {}))))
              [[:dt {:key "t$sketch"} "sketch"]
               [:dd {:key "d$sketch" :class "attr-row"}
                [:span {:on-click (fn [_] (open-sketch! (.slice (:elk-id sel) 2)))}
                 [:span {:class "attr-val"} (sketch-count (:sketch (:attrs sel)))]
                 [:button {:class "attr-btn" :type "button" :title "Open the sketch"
                           :on-click (fn [e] (.stopPropagation e) (open-sketch! (.slice (:elk-id sel) 2)))}
                  "✎"]
                 (when editable
                   [:button {:class "attr-btn attr-del" :type "button" :title "Delete the sketch"
                             :on-click (fn [e] (.stopPropagation e) (post-edit! [(editor/del-attr-op tgt "sketch")]))}
                    "×"])]]])
            (mapcat (fn [[k v]]
                      [[:dt {:key (str "t" k)} k]
                       (if editable
                         (attr-edit-row sel tgt k v (editor/scalar? v) editing)
                         [:dd {:key (str "d" k)} (format/value->hiccup v)])])
                    (format/visible-attrs sel))))
     (when editable (attr-add-row sel tgt))]))

(defn- selection-toolbar
  "Floating bottom-center toolbar: the selection's edit tools (or, with
  nothing selected, what can be created), the layout toggle, and above
  them the pop-out while keys are pending. The inspector panel itself
  stays read/data-only."
  [st]
  (let [sel (:selected st)]
    [:div {:id "selection-toolbar"}
     (when (some? (:chord st)) (chord-popout st))
     (action-bar st sel (when (some? sel) (editor/target sel)))]))

(defn- banner-close
  "The banner's × — dismisses it without the click reaching the banner."
  [dismiss!]
  [:button {:class "banner-close" :type "button" :title "Dismiss" :aria-label "Dismiss"
            :on-click (fn [e] (.stopPropagation e) (dismiss!))}
   "×"])

(defn- banner
  "A banner: its text, and × when `dismiss!` is given (clicking the text
  does `on-click`, default the same dismissal)."
  [cls text dismiss! & [on-click]]
  [:div {:id "banner" :class (str cls (when (some? dismiss!) " dismissible"))
         :on-click (fn [_] (when-let [f (or on-click dismiss!)] (f)))}
   [:span {:class "banner-text"} text]
   (when (some? dismiss!) (banner-close dismiss!))])

(defn- banner-view
  "The one banner shown, most urgent first. Every one but \"not
  connected\" can be dismissed: an edit, navigation or notice error
  clears; the graph error and the warnings hide until their text changes
  (editor/banner-visible?)."
  [{:keys [error graph collapsed edit-error disconnected nav-error step-error notice
           dismissed-error dismissed-warnings]}]
  (let [warn-text (.join (or (:warnings graph) []) "\n")]
    (cond
      disconnected
      (banner "error" "Not connected: the simpleviz server is not running. Restart it to resume live reload." nil)

      (some? edit-error)
      (banner "error" (str "Edit failed: " edit-error) #(swap! state assoc :edit-error nil))

      (some? nav-error)
      (banner "error" nav-error #(swap! state assoc :nav-error nil))

      (some? step-error)
      (banner "error" step-error #(swap! state assoc :step-error nil))

      (some? notice)
      (banner "error" notice #(swap! state assoc :notice nil))

      (editor/banner-visible? error dismissed-error)
      (banner "error" error #(swap! state assoc :dismissed-error error))

      (editor/banner-visible? warn-text dismissed-warnings)
      (banner (str "warning" (when collapsed " collapsed")) warn-text
              #(swap! state assoc :dismissed-warnings warn-text)
              #(swap! state update :collapsed not))

      :else nil)))

(defn- item->payload [item]
  (let [nm (str (if (nil? (:name item)) "" (:name item)))
        fallback (if (= (:kind item) "edge")
                   (str (:source item) " → " (:target item))
                   (:id item))]
    (cond-> {:kind (:kind item)
             :elk-id (:id item)
             :title (if (pos? (.-length nm)) nm fallback)
             :subtitle (str (if (nil? (:type item)) "" (:type item)))
             :attrs (:attrs item)
             :diff (:diff item)
             :changed (:changed item)
             :pairs (:pairs item)}
      (= (:kind item) "edge") (assoc :source (:source item) :target (:target item)))))

(defn- refresh-selection
  "st with :selected re-derived from scene sc: the payload is a snapshot,
  so after a reload its attrs would otherwise show the pre-edit values
  until the element is clicked again. Cleared when the element is gone —
  and so is what select mode holds."
  [st sc]
  (let [st (if-let [sel (:selected st)]
             (let [item (some (fn [it] (when (= (:id it) (:elk-id sel)) it)) (:items sc))]
               (assoc st :selected (if (some? item) (item->payload item) nil)))
             st)]
    (if-let [m (:multi st)]
      (let [here (set (map :id (:items sc)))]
        (assoc st :multi (assoc m :ids (set (filter (fn [id] (contains? here id)) (:ids m))))))
      st)))

(defn- cycle-diff! [status]
  (let [stops (get (scene/diff-stops (:scene @state)) status)]
    (when (pos? (.-length stops))
      (let [idx (mod (inc (get (:diff-cursors @state) status -1))
                     (.-length stops))
            item (nth stops idx)]
        (swap! state (fn [st]
                       (-> st
                           (assoc-in [:diff-cursors status] idx)
                           ;; one element selected: select mode ends
                           (assoc :selected (item->payload item) :multi nil))))
        (canvas/center-on! item)))))

(defn- legend-row [st status stops]
  (let [n (.-length stops)
        idx (get (:diff-cursors st) status)]
    [:button {:key status :type "button"
              :class (str "dl-row" (if (zero? n) " dl-empty" ""))
              :disabled (zero? n)
              :title (if (zero? n)
                       (str "no " status " elements")
                       (str "jump to the next " status " element"))
              :on-click (fn [e] (.stopPropagation e) (cycle-diff! status))}
     [:span {:class (str "dl-key dl-" status)} (get diff-glyphs status)]
     [:span {:class "dl-label"} status]
     [:span {:class "dl-count"}
      (if (some? idx) (str (inc idx) "/" n) (str n))]]))

(defn- edit-target-btn [st side ok]
  (let [active (= (:edit-target st) side)]
    [:button {:key side :type "button"
              :class (str "dl-target" (if active " active" ""))
              :disabled (not ok)
              :title (when-not ok "PNG or SVG side is read-only")
              :on-click (fn [e] (.stopPropagation e) (swap! state assoc :edit-target side))}
     side]))

(defn- edit-target-row [st g]
  (when (or (:editable g) (:editable-old g))
    [:div {:class "dl-edit-target"}
     [:span {:class "dl-label"} "edit:"]
     (edit-target-btn st "old" (:editable-old g))
     (edit-target-btn st "new" (:editable g))]))

(defn- legend-view [st]
  (when-let [cmp (:compare (:graph st))]
    (let [stops (scene/diff-stops (:scene st))]
      [:div {:id "diff-legend"}
       [:div {:class "dl-files"}
        ;; two steps are named by their labels, which may hold a /
        (if (some? (:step-compare st))
          (str (:old cmp) " → " (:new cmp))
          (str (format/basename (:old cmp)) " → " (format/basename (:new cmp))))]
       (legend-row st "added" (get stops "added"))
       (legend-row st "modified" (get stops "modified"))
       (legend-row st "removed" (get stops "removed"))
       (edit-target-row st (:graph st))])))

(defn- trail-view
  "The files followed to reach the one shown, root first, each a
  button back to it; the current file last as plain text. Shown only
  once a ref has been followed (or the page loaded with a trail) — also
  when the file failed to open, so the crumbs lead back."
  [st]
  (let [trail (:trail (:nav st))]
    (when (and (seq trail) (some? (or (current-path st) (:file (:nav st)))))
      (into [:div {:id "trail"}]
            (concat
             (apply concat
                    (map-indexed
                     (fn [i {f :path}]
                       [[:button {:class "trail-crumb" :type "button" :key (str "c" i)
                                  :title (str "back to " f)
                                  :on-click (fn [e]
                                              (.stopPropagation e)
                                              (navigate! (editor/crumb-url trail i (or (current-path st) (:file (:nav st)))
                                                                         {:compare (when-not (page? st) (:compare st))})))}
                         f]
                        [:span {:class "trail-sep" :key (str "s" i)} "›"]])
                     trail))
             [[:span {:class "trail-current" :key "cur"}
               (or (current-path st) (:file (:nav st)))]])))))

(def ^:private tooltip-el (js/document.getElementById "tooltip"))
;; the item the tooltip currently shows — its content is re-rendered only
;; when the pointer crosses onto another item, not on every move
(def ^:private tooltip-item (atom nil))

(defn- hide-tooltip! []
  (reset! tooltip-item nil)
  (set! (.-hidden tooltip-el) true))

(defn- tooltip-view [tip]
  [:div
   [:div {:class "tip-title"} (:title tip)]
   (when (pos? (.-length (:attrs tip)))
     (into [:dl]
           (mapcat (fn [[k v]]
                     [[:dt {:key (str "t" k)} k]
                      [:dd {:key (str "d" k)} (format/value->hiccup v)]])
                   (:attrs tip))))])

(defn- place-tooltip!
  "Below-right of the pointer, flipped to the other side where it would
  leave the viewport."
  [cx cy]
  (let [w (.-offsetWidth tooltip-el)
        h (.-offsetHeight tooltip-el)
        x (if (> (+ cx 14 w) js/window.innerWidth) (- cx 14 w) (+ cx 14))
        y (if (> (+ cy 14 h) js/window.innerHeight) (- cy 14 h) (+ cy 14))]
    (set! (.-left (.-style tooltip-el)) (str (js/Math.max 0 x) "px"))
    (set! (.-top (.-style tooltip-el)) (str (js/Math.max 0 y) "px"))))

(defn- item-at
  "The scene item (or collapse button) under the canvas pointer event e."
  [e]
  (when-let [s (:scene @state)]
    (let [rect (.getBoundingClientRect (.-currentTarget e))
          k (:k canvas/view)]
      (hit/hit-test s (hit/client->graph canvas/view
                                         (- (.-clientX e) (.-left rect))
                                         (- (.-clientY e) (.-top rect)))
                    (/ 8 k) k))))

(defn- set-over-item!
  "Mark the canvas as under the pointer's clickable item (the pointer
  cursor) or not (the mode's cursor, see style.css)."
  [canvas on?]
  (.toggle (.-classList canvas) "over-item" on?))

(defn- update-hover!
  "Show the hovered element's name and attrs in the tooltip. Direct DOM
  writes: no state, no re-render of the app; the tip is rebuilt only
  when the hovered item changes."
  [e]
  (let [item (item-at e)
        ;; tooltip-item is set only while the tip shows it
        same? (and (some? item) (identical? item @tooltip-item))
        tip (when-not same? (hit/hover-tip item))]
    (set-over-item! (.-currentTarget e) (some? item))
    (cond
      same? (place-tooltip! (.-clientX e) (.-clientY e))
      (some? tip) (do (reset! tooltip-item item)
                      (render tooltip-el (tooltip-view tip))
                      (set! (.-hidden tooltip-el) false)
                      (place-tooltip! (.-clientX e) (.-clientY e)))
      :else (hide-tooltip!))))

(defn- canvas-view []
  [:canvas
   {:id "canvas" :key "the-canvas"
    :on-pointermove
    (fn [e]
      ;; a held button is a pan or a click in progress — no tooltip then
      (if (pos? (.-buttons e))
        (do (set-over-item! (.-currentTarget e) false)
            (hide-tooltip!))
        (update-hover! e)))
    :on-pointerleave (fn [e]
                       (set-over-item! (.-currentTarget e) false)
                       (hide-tooltip!))
    ;; a double click opens the sketch under it
    :on-dblclick (fn [e]
                   (let [item (item-at e)]
                     (when (and (some? (:sketch (or item {}))) (nil? (:pick @state)) (nil? (:multi @state))
                                (not (presenting? @state)))
                       (hide-tooltip!)
                       (open-sketch! (.slice (:id item) 2)))))
    :on-click
    (fn [e]
      ;; drag-ending clicks never arrive here: pointer capture (acquired
      ;; only mid-drag) retargets them to the wrap
      (let [item (item-at e)
            pick (:pick @state)]
        (cond
          ;; select mode: a node or box joins the selection, or leaves it
          (and (nil? pick) (some? (:multi @state)))
          (cond (= (:kind item) "collapse-button") (toggle-collapse! (.slice (:box-id item) 2))
                (hit/selectable? item (absent-status @state))
                (swap! state update-in [:multi :ids]
                       (fn [ids] (if (contains? ids (:id item)) (disj ids (:id item)) (conj ids (:id item))))))

          (some? pick)
          ;; picking: a collapse-button hit is not a valid target (ignore,
          ;; keep picking, no mode toggle); a miss cancels; a valid-kind
          ;; hit sends the op and clears :pick; an invalid-kind hit keeps
          ;; picking.
          (cond
            (nil? item) (cancel-pick!)
            (= (:kind item) "collapse-button") nil
            :else (let [parent (get (:parent-of (:graph @state)) (:id item))
                        ops (editor/pick-ops pick (assoc item :parent parent))]
                    (when (some? ops)
                      (cancel-pick!)
                      ;; a new edge is named first: the prompt posts the ops
                      (if (= (:mode pick) "connect")
                        (swap! state assoc :id-entry {:for "edge" :ops ops :text ""})
                        (post-edit! ops)))))
          (= (:kind item) "collapse-button")
          (toggle-collapse! (.slice (:box-id item) 2))
          :else
          (on-select (when (some? item) (item->payload item))))))}])

(defn- current-edit-target-editable?
  "Can the graph shown be edited? Never while presenting."
  [st]
  (when-let [g (:graph st)]
    (and (not (presenting? st))
         (boolean (if (= (:edit-target st) "old") (:editable-old g) (:editable g))))))

(defn- toggle-help! []
  (swap! state update :help not))

(defn- help-section [title & paras]
  (into [:section [:h3 title]]
        (mapv (fn [p] [:p p]) paras)))

(defn- help-view [st]
  (when (:help st)
    [:aside {:id "help-panel"}
     [:button {:id "help-close" :type "button" :aria-label "Close help"
               :on-click (fn [e] (.stopPropagation e)
                           (swap! state assoc :help false))}
      "×"]
     [:h2 "How to use"]
     (help-section
      "Navigate"
      "Drag to pan, scroll to zoom. Hover an element to see its name and attributes; click it to inspect and edit them. A node of type database is drawn as a cylinder; :text on a node or box shows inside it, on an edge under its label. A double border marks a node with a :ref, a dotted border a node or box with an :md-ref (a linked markdown doc — \"open md\", f m, edits it); the mark on a node's corner is its :state — grey disc new, blue half disc in-progress, red square blocked, green check done. :image \"img/logo.png\" shows a picture in a node; a :ref to an .mp4 or .webm marks it with ▶, and following it plays the video. :highlight true draws a thin ring in the accent color round a node, box or edge. The − in a box header collapses the box to a single node — the panel on the left lists collapsed boxes and re-expands them."
      "A :pair (\"views/deploy.edn#api\", or a vector of them) links a node or box to the same thing in another graph. The ⇄ mark on an element's bottom-left corner shows its pairs — red when one is broken; the inspector lists them, those declared here and those pointing here. Click one, or use \"follow pair\" (f p, or f p 1–9 with several — the inspector numbers them), to open that graph with the element selected.")
     (help-section
      "Edit"
      "When the served file is editable EDN, the floating toolbar at the bottom holds the tools for the current selection, grouped by first key with options that pop out: delete, edge direction, and pick modes such as \"add edge\" (click the other element on the canvas, then name the edge; Esc cancels). New nodes and boxes are created by name: the prompt types a name, and the id is derived from it — lowercased, illegal characters turned into dashes; name::type also sets the type. With nothing selected it creates a standalone node or box. A :ref attribute naming another graph file (relative path) makes \"follow ref\" open it — in a suffix comparison (simpleviz graph.edn next) it opens that file's own comparison; the trail at the top leads back. Following a ref to an .edn file that does not exist yet creates it as an empty graph — in a comparison the side picked by the old|new toggle."
      "A node can hold a sketch: a s with the node selected, or a double click on its sketch, opens it large. Draw rectangles, ellipses, lines, arrows, text and pen strokes, or place pictures of the served folder; drag an object to move it, its handles to resize it (Shift keeps the proportions), double-click a shape to type into it. Drag from an empty spot, or with Area (s) from anywhere, to select every object wholly inside; Shift adds to the selection, and what you do next acts on all of them, the corners around them resizing them together. Scroll to zoom (+, - and 0 too), hold Space and drag to move around. Every change is saved to the file as the node's :sketch. Ratio is its width to its height, In the node how large the node shows it; Sync to writes it to a .png (1920 pixels on the longer side) or an .svg, which stays sharp at any size, whenever it changes, while the graph is open here, and never over a picture it didn't write."
      "In the inspector, click a value or its ✎ to edit it inline — Enter commits, Shift+Enter inserts a line break, Escape cancels. × deletes an attribute; the key/value row at the bottom adds one. Ctrl+Z or ↶ undoes the last edit."
      "\"open md\" (f m) opens the markdown file a node's or box's :md-ref names in a text panel on the right; ⤢ makes it fill the window, Esc docks it again. Ctrl+S or Save writes it, and so does closing it (×) or opening another; a missing file is created on the first save. Format (while editing the text, an md page's too) tidies the markdown — headings, tables, bullets, blank lines and trailing spaces, code left as it is — Ctrl+Z (u in vi mode) undoes it. If the file changes on disk while you have unsaved edits, the panel says so — Reload takes the file, Overwrite keeps yours."
      "vi (top of a doc's text) turns on vi keys for the text of every doc, until you turn them off: Esc for normal mode, i a I A o O for insert; h j k l w b e W B E 0 ^ $ gg G f t F T ; , { } / ? n N move, with a count too; d c y take a motion or a text object (iw aw i\" a\" i( a( i[ i{ …), dd cc yy D C Y; x X s S r J ~ p P edit, v and V select, u and Ctrl+R undo and redo, . repeats. :w saves, :q closes the doc panel — on an md page it shows the text read — :wq does both, :12 goes to line 12. A bare Esc in normal mode still docks the panel; :q! drops unsaved edits first.")
     (help-section
      "md pages"
      "simpleviz notes.md opens a markdown file rendered, in a centered column — headings, emphasis, quotes, lists and task lists, links, pictures, tables, footnotes, code; Edit switches to the plain text, Read back. Its links to graphs and md files follow on click — [text](sub/graph.edn), ![img](x.png), [text](other.md), reference links too; [text](graph.edn#api) opens the graph with that node or box selected, #web,api with the edge between the two; relative to the md file, never above the served folder. In the plain text a » in the gutter marks each line with such a link (»2 lists the links of that line). A graph or exported image opens to the right of the text, its link and » highlighted, and works like any graph; ⤢ full view opens it on its own, × closes it. A link to a graph in the md file's folder or below that isn't there yet offers, on the right, to create it empty or as a copy of another graph of the served folder — the copy keeps its :ref paths as written. A link with ?compare=next — [text](graph.edn?compare=next) — shows the graph compared with its fork graph-next.edn, refs followed inside it too. An md file opens in place of this one; the trail at the top leads back. Unsaved text is saved before you leave the page — when that fails you stay. A :ref to an .md file opens it the same way; the doc panel of :md-ref has the » gutter too."
      "A table cell starting with =( is a formula: the cell shows its result, the formula on hover. Columns are letters, rows the body rows from 1: (sum :b) adds column b, (sum :a 4 8 :b 1 4) rows 4 to 8 of a and 1 to 4 of b; table, avg, count, min and max take the same ranges, the rest is plain Clojure. A ```simpleviz-table block right above the table formats cells: pairs of a range and a fn, run top to bottom on each cell's value (and its place, {:row :col :raw}) — [:c] #(str %1 \" €\") shows what it returns, [:d] (fn [v _] {:color \"red\"}) colours the cell (:color, :background, :border, plus :text). Formulas see the plain values; formula cells are in no range. A block starting >> [sales](data/sales.csv) (then optionally >> [:item :qty] — fields, needed for .json, .jsonl, .edn) puts data behind the table: its formulas then address the data — columns in the order of the fields, rows the records — and (rows) gives every record as a map {:a … :b …}."
      "A ```simpleviz-chart-table block right below a table shows it as a chart — {:kind :bar :x :a :y [:b :c]}, :kind :bar, :line or :scatter, plus :rows [1 4], :stack true, :horizontal true, :title — and its Table button switches to the table and back; a formula is charted by its number. A ```simpleviz-chart block charts a data file alone: >> [sales](sales.csv), then >> [\"units\" \"price\"], its fields as the letters, then the map."
      "Present shows the page as slides: a line of just --- starts the next one, and a slide whose first line is > [text](path) — > and just a link, any other > line stays a quote; >> works too — shows that graph, md file, picture or video beside its text (a graph link with ?compare=next shows it compared with its fork). → or space steps forward, ← back, Home and End jump; Esc leaves. The graph can be hovered, inspected, panned and collapsed, not edited. A slide whose first line is ?? name asks a question: its - [ ] lines are the choices, [x] the right one; ??? asks for Submit before → goes on, then shows the right choice and the explanation indented under the one picked. The answers are kept in talk.answers.edn beside talk.md.")
     (help-section
      "Keys"
      "Chords act on the selection, when no text field has focus (the toolbar buttons show them); the first key opens a pop-out of what comes next, which can be clicked too: d d delete · e 1/2/3/4 edge direction → ← ↔ — · c s / c t change an edge's source / target · c b turn the selected node into a box (it keeps its edges) · c n turn the selected box into a node, what it held beside it and connected to it · a e add edge · a s open the node's sketch · a b add to box (node) or add a box as member (box) · a n add a node as member (box) — either moves it out of the box it was in · n n n new node (connected to the selected node, or inside the selected box) · n n b new box (inside the selected box) · n n s new node in the selection's box · n n c / n n i new node in the selection's box, connected from / to it · n n e split the selected edge with a new node · n b wrap the selection in a new box · r r rename the id · r n take a node out of the selected box · r b take the selected node out of its box · f r follow the selection's :ref · f p follow the selection's pair (f p 1–9 with several) · f m open the selection's :md-ref doc (Ctrl+S saves it) · s s select mode: click nodes and boxes to add or drop them · s a select all · s r select by dragging a rectangle · then y y copy / x x cut / d d delete them — a box with what it holds, and the edges among them all · p p paste what was copied or cut, here or in another graph (into the selected box; a taken id gets -1). Esc cancels a pending chord and ends select mode; ? toggles this help; Ctrl+Z undoes.")
     (help-section
      "Steps"
      ":steps in the file lists states of the graph, each an editscript change of the one before ([path op value], op :+ :- :r). Steps (bottom left) shows them — click one, or ◂ ▸; the page animates the change. + adds a step after the one shown: while a step shows, your edits change that step, and the steps after it build on it. Its name, its edits as text (Save, Ctrl+Enter) and delete are under the list. compare with shows what changes from another step to the one shown, read-only, styled like a comparison with a fork; × stops. Presenting, a graph with steps has Next at the bottom right; a slide link with ?step=2 (a number, start or a step's name) shows that step, ?step=1..3 compares step 1 with step 3.")
     (help-section
      "Compare"
      "Serving a file with a suffix (simpleviz graph.edn next) renders it against its fork graph-next.edn as one merged diagram: added elements get a green +, modified an amber ~ (select for an old → new list), removed ones stay as red dashed ghosts. Click a legend row to jump through the changes; the old|new toggle picks which file edits apply to.")
     (help-section
      "Export"
      "⇩ opens the export menu: PNG downloads the diagram as an image, SVG as a vector drawing, both with the source EDN embedded. Either can be served again, compared, or turned back into EDN with \"simpleviz extract\".")
     (help-section
      "Manual layout"
      "✥ (top right) places nodes and boxes by hand: the first time, every top-level node and box gets a :pos [col row] on a grid of 20 px cells, where the layout had it (Ctrl+Z takes that back). While ✥ is on, drag a node or box — a box by its header or an empty part, its contents along — and it snaps cell by cell inside what holds it; letting go writes its :pos, counted inside its box for a nested one. The first drag inside a box places all it holds where it is, in the same edit, and the box then fits what it holds. ✥ or Esc ends arranging. Boxes nobody arranged inside still lay out their insides; edges between elements placed by hand run level where their ends share rows, plumb where they share columns, else bend once at a right angle — round an element in the way when they can. While arranging, the end of an edge routed by hand (a small ring) drags along the sides of its node or box, on half cells: letting go writes the edge's :ends, and the edge keeps to it — drag ends apart where edges run along one another. auto drops every :pos and :ends, after asking.")
     (help-section
      "Theme"
      "The theme menu at the top picks your theme, one of the twelve built-ins, for every graph without :theme; it's kept in ~/.simpleviz, and default follows your system's light or dark. A graph file can set its own theme instead — :theme :nord, or overrides on one such as {:base :nord :accent \"#b58900\"} — which wins: the menu then shows it, marked (file), and you change it in the file.")]))

;; ---- manual layout (simpleviz.manual) ----

(defn- arrangeable?
  "Can the graph shown be placed by hand: an editable file, not a
  comparison (an element the edited side lacks would fail the edit)."
  [st]
  (and (some? (:scene st)) (current-edit-target-editable? st) (nil? (:compare (:graph st)))))

(defn- arranging?
  "Does dragging move elements: ✥ is on and the graph is placed by hand
  (an undone or failed first placement leaves ✥ on over an automatic
  layout)."
  [st]
  (and (:arrange st) (arrangeable? st) (manual/manual? (:graph st))))

(defn- show-saved-layout!
  "Back to the layout the file says, after a drag that wrote nothing."
  []
  (when-let [e (.get layout-cache (cache-key (:collapsed-boxes @state)))]
    (when (some? (:scene e)) (show-layout! e))))

(defn- pos-op [id [col row]]
  (editor/set-attr-op (editor/elk-target id) "pos" (str "[" col " " row "]") false))

(defn- ^:async toggle-arrange!
  "✥: arrange on or off. Turned on in a file laid out automatically, it
  first gives every top-level node and box the cell nearest where the
  layout shown put it — one edit, Ctrl+Z takes it back — and arranges
  once that went through."
  []
  (let [st @state
        entry (.get layout-cache (cache-key (:collapsed-boxes st)))]
    (cond
      (arranging? st) (swap! state assoc :arrange false)
      (manual/manual? (:graph st)) (swap! state assoc :arrange true)
      ;; only from the layout on screen: a demoted one may name
      ;; elements an edit since removed
      (some? (:scene entry))
      (do (js-await (post-edit! (mapv (fn [[id cell]] (pos-op id cell)) (manual/snapshot (:layout entry)))))
          (when (nil? (:edit-error @state)) (swap! state assoc :arrange true))))))

(defn- auto-layout!
  "Drop every :pos and edge :ends, after asking: the layout is automatic
  again."
  []
  (when (js/confirm "Forget where you placed the nodes, boxes and edge ends and lay the graph out automatically again?")
    (let [g (:graph @state)
          ops (-> (vec (keep (fn [n] (when (some? (:pos n)) (editor/del-attr-op (editor/elk-target (str "n:" (:id n))) "pos")))
                             (js/Object.values (:nodes g))))
                  (into (keep (fn [b] (when (some? (:pos b)) (editor/del-attr-op (editor/elk-target (str "b:" (:name b))) "pos"))))
                        (:boxes g))
                  (into (keep (fn [e] (when (some? (:ends (:attrs e)))
                                        (editor/del-attr-op {:section "edges" :id (:nodes (:attrs e))} "ends"))))
                        (:edges g)))]
      (swap! state assoc :arrange false)
      (post-edit! ops))))

(defn- ends-op
  "The op putting the end of file edge `e` on elk id `id` at `anchor`
  ([side off]), its other end as it is: :ends holds one per end of the
  edge's key, nil for one left free."
  [e id anchor]
  (let [names (:nodes (:attrs e))
        now (fn [nm] (some (fn [[k v]] (when (= nm (.slice k 2)) v)) (js/Object.entries (or (:ends e) {}))))
        text (fn [a] (if (nil? a) "nil" (str "[:" (first a) " " (second a) "]")))]
    (editor/set-attr-op {:section "edges" :id names} "ends"
                        (str "[" (.join (mapv (fn [nm] (text (if (= nm (.slice id 2)) anchor (now nm)))) names) " ") "]")
                        false)))

(defn- draggable-end
  "{:edge :end :file-edge} of the edge end under graph point gx gy in
  the placed layout, when it can be put on a side: an edge routed by
  hand, one edge of the file (not several gathered by a collapsed box)
  ending on that element itself. A selected edge goes first."
  [st placed g gx gy]
  (let [sel (:selected st)
        hit (manual/end-at placed {:x gx :y gy} (when (= "edge" (:kind sel)) (:elk-id sel)))
        shown (when hit (some #(when (= (:edge hit) (:id %)) %) (:edges g)))
        fe (when hit (some #(when (= (:edge hit) (:id %)) %) (:edges (:graph st))))]
    (when (and (some? fe) (some? shown) (not (> (or (:aggregated shown) 1) 1))
               (some #(= (.slice (:end hit) 2) %) (:nodes (:attrs fe))))
      (assoc hit :file-edge fe))))

(defn- end-drag
  "Dragging edge end `hit` (draggable-end) along the sides of its
  element: the view shows it on the side nearest the pointer, and
  letting go writes the edge's :ends."
  [placed g entry {:keys [edge end file-edge]} gx gy]
  (let [cur (atom nil)]
    {:move (fn [dx dy]
             (let [a (manual/end-anchor placed end {:x (+ gx dx) :y (+ gy dy)})]
               (when (and (some? a) (not= a @cur))
                 (reset! cur a)
                 (let [g' (manual/with-end g edge end a)
                       placed' (manual/place (:layout entry) g')]
                   (swap! state assoc :placed placed'
                          :scene (scene/build-scene {:layout placed' :graph g' :colors (:colors entry)
                                                     :measure canvas/measure}))))))
     :end (fn []
            (cond (nil? @cur) nil
                  (not (arranging? @state)) (show-saved-layout!)
                  :else (-> (post-edit! [(ends-op file-edge end @cur)])
                            (.then (fn [_] (when (some? (:edit-error @state)) (show-saved-layout!)))))))
     :cancel show-saved-layout!}))

(defn- arrange-drag
  "The canvas's drag hook: while arranging a hand-placed graph, a press
  on the end of an edge routed by hand drags that end along the sides
  of its element (end-drag). A press on a node or box — the innermost
  under the pointer, a node before a box — drags it inside its
  container: the view shows it on the cell under the pointer, and
  letting go writes that cell as its :pos. The first drag inside a box
  laid out automatically writes, in the same edit, the cells of what
  else it holds (manual/pins), so nothing jumps."
  [gx gy]
  (let [st @state
        placed (:placed st)
        entry (.get layout-cache (cache-key (:collapsed-boxes st)))
        g0 (when (and (arranging? st) (some? placed) (some? entry))
             (collapse-boxes (:graph st) (:collapsed-boxes st)))
        hit (when (some? g0) (draggable-end st placed g0 gx gy))]
    (cond
      (some? hit) (end-drag placed g0 entry hit gx gy)
      (some? g0)
      (when-let [id (manual/element-at placed {:x gx :y gy})]
        (let [g g0
              {:keys [origin at cell]} (manual/frame placed id)
              pinned (manual/pins placed g id)
              start cell
              cur (atom start)]
          {:move (fn [dx dy]
                   (let [p (manual/xy->cell (+ (:x at) dx) (+ (:y at) dy) origin)]
                     (when (not= p @cur)
                       (reset! cur p)
                       (let [g' (manual/with-cells g (assoc pinned id p))
                             placed' (manual/place (:layout entry) g')]
                         (swap! state assoc :placed placed'
                                :scene (scene/build-scene {:layout placed' :graph g' :colors (:colors entry)
                                                           :measure canvas/measure}))))))
           ;; Esc mid-drag ended arranging: nothing is written
           :end (fn []
                  (cond (= @cur start) nil
                        (not (arranging? @state)) (show-saved-layout!)
                        :else (-> (post-edit! (mapv (fn [[i c]] (pos-op i c)) (assoc pinned id @cur)))
                                  (.then (fn [_] (when (some? (:edit-error @state)) (show-saved-layout!)))))))
           :cancel show-saved-layout!})))))

(defn- hint-view
  "The line above the toolbar: the pending chord's completions, else the
  active pick mode's instruction, else the open edge-name prompt's."
  [st]
  (cond
    (some? (:flash st))
    [:div {:id "pick-hint"} (:flash st)]

    (some? (:multi st))
    [:div {:id "pick-hint"}
     (if (:rect (:multi st))
       "drag a rectangle around nodes and boxes — Esc cancels"
       (str (count (:ids (:multi st))) " selected — click nodes and boxes to add or drop them · "
            "y y copy · x x cut · d d delete — Esc ends"))]

    (some? (:pick st))
    [:div {:id "pick-hint"} (:pick-hint st) " — Esc cancels"]
    (= "edge" (:for (:id-entry st)))
    [:div {:id "pick-hint"} "name the new edge — Enter creates it, Esc cancels"]))

(defn- theme-menu-view
  "Your theme, for every graph without :theme (see editor/theme-menu):
  picking one saves it for every graph and repaints. A file's :theme
  wins — the menu then shows it, marked (file), disabled. Options carry
  :selected — reagami sets it as a property, so the menu follows."
  [g pref]
  (let [{:keys [value disabled title file]} (editor/theme-menu g pref)
        opt (fn [v label & [off]]
              [:option {:value v :selected (= v value) :disabled (boolean off)}
               (if (and file (= v value)) (str label " (file)") label)])]
    (into [:select {:id "theme-select" :title title :disabled disabled
                    :on-click (fn [e] (.stopPropagation e))
                    :on-change (fn [e]
                                 (let [el (.-target e)
                                       v (.-value el)]
                                   (save-pref! {:theme v})
                                   ;; paint first: the swap re-renders synchronously
                                   (apply-theme! (effective-theme (:graph @state) v (:theme @state)))
                                   (swap! state assoc :theme-pref (if (seq v) v nil))
                                   ;; hand the keys back to the chords
                                   (.blur el)))}
           (opt "" "default (follow the OS)")]
          (cond-> (mapv (fn [n] (opt n n)) themes/NAMES)
            (= value "custom") (conj (opt "custom" "custom" true))))))

(defn- load-view [st]
  [:div {:id "loadscreen"}
   [:div {:class "load-spinner"}]
   [:div {:class "load-title"} "simpleviz"]
   [:div {:class "load-stage"} (or (:load-stage st) "loading…")]])

(defn- export-menu-view
  "The ⇩ button's menu: one item per export format. Choosing one closes
  it; so do Esc and a press outside it (see the listeners at init)."
  []
  (let [item (fn [label hint export!]
               [:button {:class "em-item" :type "button" :role "menuitem"
                         :on-click (fn [e]
                                     (.stopPropagation e)
                                     (swap! state assoc :export-menu false)
                                     (export!))}
                label [:span {:class "em-hint"} hint]])]
    [:div {:id "export-menu" :role "menu"}
     (item "PNG" "image" export-png!)
     (item "SVG" "vector" export-svg!)
     [:div {:class "em-note"} "Both embed the source EDN."]]))

;; the open doc's text and its colored lines, built once per text
(def ^:private source-lines (atom {:text nil :lines nil}))

(defn- source-view
  "The doc's text colored, under the textarea, whose own text is
  transparent: a block per line, as the gutter's mirror lays it out."
  [md]
  (let [text (:text md)
        ls (if (= text (:text @source-lines))
             (:lines @source-lines)
             (:lines (reset! source-lines
                             {:text text
                              :lines (mapv (fn [l] (into [:div] (if (seq l) l ["\u200b"])))
                                           (mdsource/lines text))})))]
    (into [:div {:id "md-hl" :aria-hidden "true" :on-render (fn [_] (sync-gutter-scroll!))}] ls)))

(defn- gutter-view [st]
  (let [{:keys [marks height scrollbar]} (:md-marks st)
        menu (:link-menu st)
        side (when (page? st) (:side st))]
    [:div {:id "md-gutter" :style {:right (str (or scrollbar 0) "px")}}
     (into [:div {:class "md-gutter-inner" :style {:height (str (or height 0) "px")}}]
           (map (fn [m]
                  (let [ls (:links m)
                        one (= 1 (count ls))]
                    [:button {:class (str "md-mark" (when (:bad m) " bad")
                                          (when (editor/mark-open? (:path (:md st)) m side (:compare st)) " open"))
                              :type "button"
                              :key (str "m" (:line m))
                              :style {:top (str (:top m) "px")}
                              :title (:title m)
                              :on-click (fn [e]
                                          (.stopPropagation e)
                                          (if one
                                            (follow-link! (first ls))
                                            (let [body (.closest (.-currentTarget e) ".md-body")
                                                  top (- (.-top (.getBoundingClientRect (.-currentTarget e)))
                                                         (.-top (.getBoundingClientRect body)))]
                                              (swap! state assoc :link-menu
                                                     (when-not (= (:line menu) (:line m)) {:line (:line m) :top top})))))}
                     (if one "»" (str "»" (count ls)))]))
                (or marks [])))]))

(defn- link-menu-view [st]
  (when-let [menu (:link-menu st)]
    (let [md (:md st)
          m (some (fn [m] (when (= (:line m) (:line menu)) m)) (:marks (:md-marks st)))]
      (when (some? m)
        (into [:div {:class "md-link-menu" :role "menu" :style {:top (str (:top menu) "px")}}]
              (map-indexed (fn [i l]
                             [:button {:class (str "md-link-item"
                                                   (when (some? (:error (editor/link-target (:path md) (:dest l)))) " bad"))
                                       :type "button" :role "menuitem" :key (str "l" i)
                                       :title (editor/link-title (:path md) l)
                                       :on-click (fn [e] (.stopPropagation e) (follow-link! l))}
                              (str (:label l) " → " (:dest l))])
                           (:links m)))))))

(defn- video
  "The player for the video at `src`, a page's or web URL, named `label`."
  [src label cls]
  [:video {:class cls :src src :aria-label label :controls true :preload "metadata" :playsinline true}])

(defn- video-url?
  "Does web URL `url` name a video, whatever query follows its path?"
  [url]
  (paths/video-path? (first (.split url (js/RegExp. "[?#]")))))

(defn- picture
  "Image link `l` of the md file at `md-path` as the picture, or the
  player of a video: a web URL as it is, a file of the served folder
  through /api/file; nil for anything else, which stays a link."
  [md-path l]
  (let [dest (:dest l)]
    (if (.test #"^https?:" dest)
      (if (video-url? dest)
        (video dest (:label l) "md-video")
        [:img {:class "md-img" :src dest :alt (:label l)}])
      (let [{:keys [path]} (editor/link-target md-path dest)
            kind (when (some? path) (slides/side-kind path))]
        (cond
          (= kind "video") (video (file-url path) (:label l) "md-video")
          (or (= kind "image") (= kind "export"))
          [:img {:class "md-img" :alt (:label l)
                 :src (file-url path)}]
          :else nil)))))

(defn- in-page-click
  "A click on a link within the page — a footnote and the way back:
  scroll to its target. The URL's # stays as it is: navigation reads the
  URL."
  [e]
  (when-let [a (.closest (.-target e) "a[href^='#']")]
    (.preventDefault e)
    ;; in its own container: a slide and the md file beside it may both
    ;; have a footnote 1
    (when-let [el (.querySelector (.-currentTarget e)
                                  (str "#" (js/CSS.escape (.slice (.getAttribute a "href") 1))))]
      (.scrollIntoView el {:block "center" :behavior "smooth"}))))

(defn- md-link-fn
  "Renders a link of the md page's read view: a followable one follows
  as its » does (pressed while its graph shows beside the page), a URL
  opens in a new tab, anything else is text that says why it isn't a
  link. An image shows as the picture — one that also follows (an
  exported graph) inside its link — and a video as its player, whose
  clicks are its own."
  [md-path side side-compare]
  (fn [l kids]
    (let [dest (:dest l)
          pic (when (= "image" (:kind l)) (picture md-path l))
          kids (if (some? pic) [pic] kids)]
      (cond
        (and (some? pic) (or (= :video (first pic)) (not (mdlinks/followable? dest)))) pic
        (.test #"^(https?|mailto):" dest)
        (into [:a {:href dest :target "_blank" :rel "noopener noreferrer" :title dest}] kids)
        (mdlinks/followable? dest)
        (into [:a {:href "#"
                   :class (str "md-link"
                               (when (some? (:error (editor/link-target md-path dest))) " bad")
                               (when (editor/mark-open? md-path {:links [l]} side side-compare) " open"))
                   :title (editor/link-title md-path l)
                   :on-click (fn [e] (.preventDefault e) (.stopPropagation e) (follow-link! l))}]
              kids)
        :else
        (into [:span {:class "md-link dead"
                      :title (str (if (= dest "") "a link within the page" dest)
                                  " — not a file simpleviz opens")}]
              kids)))))

;; md file → its texts → what /api/calc made of their tables: {} for a
;; text without a formula or def block, {} too while the server works,
;; {:tables …} after, {:failed msg} when it couldn't be asked — after a
;; network or server error asked again in 5 s. A text keeps its hash, so
;; looking it up costs nothing; past 50 the one used longest ago goes —
;; unless the render now on the page uses it too (the PDF shows every
;; slide at once). Texts without a formula aren't kept: may-calc? tells
;; them apart.
(def ^:private calc-results (js/Map.))
;; the texts the last render asked calc-for! about (rerender! clears it)
(def ^:private calc-shown (js/Set.))
;; the /api/calc requests not answered yet: the PDF waits for them
(def ^:private calc-in-flight (atom 0))

(defn- calc-tick! [] (swap! state update :calc-tick (fnil inc 0)))

(defn- remember-calc! [path text v]
  (let [m (or (.get calc-results path) (let [m (js/Map.)] (.set calc-results path m) m))]
    (.delete m text)
    (.set m text v)
    (let [oldest (.-value (.next (.keys m)))]
      (when (and (> (.-size m) 50) (not (.has calc-shown oldest)))
        (.delete m oldest)))))

(defn- ^:async fetch-calc! [path text tables]
  (remember-calc! path text {})
  (swap! calc-in-flight inc)
  (let [[out retry]
        (try (let [resp (js-await (post-json "api/calc" {:path path :tables tables}))]
               (if (.-ok resp)
                 [{:tables (:tables (js-await (.json resp)))} false]
                 [{:failed (str "couldn't calculate: " (or (try (:error (js-await (.json resp))) (catch :default _ nil))
                                                           (.-status resp)))}
                  (>= (.-status resp) 500)]))
             (catch :default _ [{:failed "couldn't calculate: no server"} true]))]
    (remember-calc! path text out)
    (swap! calc-in-flight dec)
    (when retry
      (js/setTimeout (fn [] (some-> (.get calc-results path) (.delete text)) (calc-tick!)) 5000))
    (calc-tick!)))

(defn- calc-for!
  "The formula results for the tables of text from md file `path`
  (markdown/render's calc) — the path, for the data their blocks link —
  nil until the server has them, asking it the first time."
  [path text]
  (.add calc-shown text)
  (let [m (.get calc-results path)
        hit (some-> m (.get text))]
    ;; a hit is used now: it goes last — and evicts nothing, or it could
    ;; take what a slide further on in this render is about to read
    (when (some? hit) (.delete m text) (.set m text hit))
    (cond (some? (:failed hit)) hit
          (some? hit) (:tables hit)
          ;; most texts have no table to calculate: skip parsing them
          (not (markdown/may-calc? text)) nil
          :else (let [tables (markdown/calc-tables text)]
                  (if (markdown/calc? tables) (fetch-calc! path text tables) (remember-calc! path text {}))
                  nil))))

;; the read view's hiccup for the last [path text side compare calc], so
;; rerenders for anything else neither re-parse nor rebuild its handlers
(def ^:private md-view-cache (atom nil))

(defn- md-view [st]
  (let [md (:md st)
        calc (calc-for! (:path md) (:text md))
        k [(:path md) (:text md) (:side st) (:compare st) calc]
        hit @md-view-cache]
    (if (and (some? hit) (= k (:key hit)))
      (:view hit)
      (let [bs (markdown/render (:text md) (md-link-fn (:path md) (:side st) (:compare st)) calc)
            view (into [:div {:id "md-view" :on-click in-page-click}]
                       (if (seq bs) bs [[:p {:class "md-empty"} "Nothing here yet — Edit to write."]]))]
        (reset! md-view-cache {:key k :view view})
        view))))

(defn- toggle-md-edit! []
  (let [editing (not (:editing (:md @state)))]
    (swap! state assoc-in [:md :editing] editing)
    (when editing (focus-md-start!))))

(defn- md-panel [st]
  (let [md (:md st)
        reading (and (:page md) (not (:editing md)))]
    [:aside {:id "md-panel" :class (cond (:page md) "page" (:full md) "full" :else "")}
     [:div {:class "md-head"}
      [:span {:class "md-path" :title (:path md)} (:path md)]
      (when (editor/md-dirty? md) [:span {:class "md-dirty" :title "unsaved changes"} "●"])
      (when-not (:exists md) [:span {:class "md-new"} "new file"])
      [:span {:class "md-spacer"}]
      (when (and (:page md) (seq (deck st)))
        [:button {:class "md-btn md-present" :type "button" :title "Present the text as slides, split at --- lines"
                  :on-click (fn [e] (.stopPropagation e) (.blur (.-currentTarget e)) (show-slide! 0))}
         "Present"])
      (when-not reading
        [:button {:class (if (:vi-pref st) "md-btn md-vi on" "md-btn md-vi") :type "button"
                  :aria-pressed (if (:vi-pref st) "true" "false")
                  :title (if (:vi-pref st) "Vi mode is on — click to type plainly" "Edit with vi keys")
                  :on-click (fn [e] (.stopPropagation e) (toggle-vi!))}
         "vi"])
      (when-not reading
        [:button {:class "md-btn md-format" :type "button"
                  :title "Format the markdown: headings, tables, bullets, blank lines — Ctrl+Z (u in vi mode) undoes"
                  :on-click (fn [e] (.stopPropagation e) (format-md!))}
         "Format"])
      (when (:page md)
        [:button {:class "md-btn md-mode" :type "button"
                  :title (if reading "Edit the text" "Show it rendered")
                  :on-click (fn [e] (.stopPropagation e) (toggle-md-edit!))}
         (if reading "Edit" "Read")])
      (when-not (:page md)
        [:button {:class "md-btn" :type "button"
                  :title (if (:full md) "Dock (Esc)" "Fullscreen")
                  :on-click (fn [e] (.stopPropagation e)
                              (swap! state assoc-in [:md :full] (not (:full (:md @state)))))}
         (if (:full md) "⤡" "⤢")])
      [:button {:class "md-btn" :type "button" :title "Save (Ctrl+S)" :disabled (= true (:saving md))
                :on-click (fn [e] (.stopPropagation e) (save-md!))}
       "Save"]
      (when-not (:page md)
        [:button {:class "md-btn" :type "button" :title "Save and close" :aria-label "Save and close"
                  :on-click (fn [e] (.stopPropagation e) (close-md!))}
         "×"])]
     (when (some? (:error md))
       [:div {:class "md-error"}
        [:span {:class "md-error-text"} (:error md)]
        (when (some? (:conflict md))
          [:button {:class "md-btn" :type "button" :title "Discard your edits, show the file on disk"
                    :on-click (fn [e] (.stopPropagation e)
                                (swap! state update :md editor/adopt-doc (:conflict md)))}
           "Reload"])
        (when (some? (:conflict md))
          [:button {:class "md-btn" :type "button" :title "Save your text over the file on disk"
                    :on-click (fn [e] (.stopPropagation e) (save-md! true))}
           "Overwrite"])])
     (if reading
       [:div {:class "md-body"} (md-view st)]
       [:div {:class "md-body"}
        (source-view md)
        [:textarea {:id "md-text" :spellcheck "true" :value (:text md)
                    :on-scroll (fn [_] (sync-gutter-scroll!) (when (some? (:link-menu @state))
                                                                (swap! state assoc :link-menu nil)))
                    :on-input (fn [e] (swap! state assoc-in [:md :text] (.. e -target -value)))
                    :on-keydown vim-key!
                    :on-beforeinput vim-before-input!
                    :on-mouseup vim-mouse!}]
        (gutter-view st)
        (link-menu-view st)])
     (when (and (:vi-pref st) (not reading))
       (let [s (vim/status (:vim st))]
         [:div {:class "md-vim"} (if (= s "") "\u00a0" s)]))]))

(defn- present-link-fn
  "Renders the links on a slide of the md file at `md-path`: an image as
  the picture, a URL opening in a new tab, anything else as its text —
  following a file would leave the presentation."
  [md-path]
  (fn [l kids]
    (let [pic (when (= "image" (:kind l)) (picture md-path l))]
      (cond
        (some? pic) pic
        (.test #"^(https?|mailto):" (:dest l))
        (into [:a {:href (:dest l) :target "_blank" :rel "noopener noreferrer" :title (:dest l)}] kids)
        :else (into [:span] kids)))))

(defn- inline-md
  "Hiccup for a line of md inside a button: its paragraph's children."
  [text link-fn]
  (let [b (first (markdown/render text link-fn))]
    (if (= "p" (first b)) (rest b) [text])))

(defn- ask-view
  "The choices of question `a` under its slide: a box each. A ??? asks
  for Submit and then shows the answer locked, the right choice marked
  and the explanation of the one picked; a ?? takes clicks at any time."
  [st a]
  (let [link-fn (present-link-fn (:path (:md st)))
        got (slides/answer (:answers st) (:id a))
        locked (and (:submit a) (some? got))
        chosen (cond (and (:submit a) (not locked)) (:draft (:present st))
                     (some? got) (:num got)
                     :else nil)
        quiz (some :correct (:choices a))
        note (when locked (:note (nth (:choices a) (:num got) nil)))]
    (if (some? (:error a))
      [:p {:class "ask-error"} (:error a)]
      [:div {:class (str "ask" (when locked " locked"))}
       (into [:div {:class "ask-choices"}]
             (map-indexed
              (fn [k c]
                (let [on (= k chosen)]
                  (into [:button {:type "button"
                                  :class (str "ask-choice" (when on " chosen")
                                              (when (and locked quiz (:correct c)) " correct")
                                              (when (and locked quiz on (not (:correct c))) " wrong"))
                                  :aria-pressed (if on "true" "false")
                                  :disabled locked
                                  :on-click (fn [e] (.stopPropagation e) (.blur (.-currentTarget e)) (pick! a k))}]
                        (inline-md (:text c) link-fn))))
              (:choices a)))
       (when (and (:submit a) (not locked))
         [:div {:class "ask-submit-row"}
          [:button {:type "button" :class "ask-submit" :disabled (nil? chosen)
                    :on-click (fn [e] (.stopPropagation e) (.blur (.-currentTarget e)) (submit! a))}
           "Submit"]
          (when (:blocked (:present st))
            [:span {:class "ask-hint"} "Submit an answer to go on"])])
       (when (some? note)
         (into [:div {:class "md-doc ask-note"}] (markdown/render note link-fn (calc-for! (:path (:md st)) note))))])))

(defn- title-slide?
  "Is slide `s`, the i-th, the title slide? The first one, alone."
  [i s]
  (and (= i 0) (nil? (:side s)) (nil? (:ask s))))

(defn- slide-doc
  "The text of slide `s` of the md file at `md-path`, rendered."
  [md-path s]
  (into [:div {:class "md-doc" :on-click in-page-click}]
        (markdown/render (:text s) (present-link-fn md-path) (calc-for! md-path (:text s)))))

(defn- present-panel
  "The slide presented, in the md page's place: the window, or its left
  half while something shows beside it. The first slide, alone, is the
  title slide, centered. A question's choices show under its text."
  [st]
  (let [ds (deck st)
        n (count ds)
        i (:slide (:present st))
        s (nth ds i nil)]
    [:aside {:id "md-panel" :class "page"}
     [:div {:id "present-slide" :class (if (title-slide? i s) "title" "")}
      (if (some? s)
        (slide-doc (:path (:md st)) s)
        [:div {:class "md-doc"} [:p {:class "md-empty"} "No slides left — the text is empty."]])
      (when (some? (:ask s)) (ask-view st (:ask s)))
      ;; on every slide: a presenter who went on must see it too
      (when (some? (:answer-error st))
        [:p {:class "ask-error"} (:answer-error st)])
      (when (seq (:unsaved st))
        [:p {:class "ask-error"}
         (str "Answers not saved (" (.join (into-array (keys (:unsaved st))) ", ") "): "
              (last (vals (:unsaved st))))])]
     [:div {:id "present-counter"} (str (min (inc i) n) " / " n)]]))

(defn- side-body
  "What a slide's >> shows beside it, by its side {:kind :path :text}:
  the picture, the video's player, the md file rendered, or why it can't
  show."
  [{:keys [kind path text]}]
  (case kind
    "image" [:img {:src (file-url path) :alt path}]
    "video" (video (file-url path) path "side-video")
    "md" (into [:div {:class "md-doc" :on-click in-page-click}]
               (if (some? text)
                 (markdown/render text (present-link-fn path) (calc-for! path text))
                 [[:p {:class "md-empty"} "loading…"]]))
    [:div {:class "present-side-error"} text]))

(defn- no-picture
  "The side of a slide whose picture or video (`kind`) at `path` won't
  load."
  [kind path]
  {:kind "error" :text (if (= kind "video")
                         (str path " — no such video, or not one the browser plays")
                         (str path " — no such picture, or not one the browser shows"))})

(defn- present-side-view
  "Beside the slide: the md file or picture its >> names, or why it
  can't show. A graph shows on the canvas instead."
  [st]
  (when-let [side (:side (:present st))]
    [:div {:id "present-side" :class (:kind side)} (side-body side)]))

(defn- theme-vars
  "Theme map `theme` as the CSS custom properties the page's colors
  read: {\"--key\" value}."
  [theme]
  (into {} (map (fn [k] [(str "--" k) (get theme k)]) themes/CSS-KEYS)))

;; half a PDF page, in CSS px: a 1280×720 page (style.css's @page, and
;; browser.clj's slide-size) split for a slide and what shows beside it
(def ^:private print-half {:width 640 :height 720})

(defn- print-view
  "The deck laid out for its PDF (pdf-export): a page per slide, the
  size browser.clj prints, each with what its >> shows beside it — a
  graph as the SVG of its scene, a page per step of a graph with steps
  (editor/print-pages) — and its number. A page whose graph has its own
  :theme takes it, as presenting does. A question shows its choices,
  unanswered."
  [st]
  (let [path (:path (:md st))
        ds (deck st)
        n (count ds)
        unanswered (assoc st :answers {} :present {})]
    (into [:div {:id "print"}
           ;; only here: printing the page itself keeps the browser's pages
           [:style "@page { size: 1280px 720px; margin: 0; }"]]
          (map
           (fn [{i :slide side :side step :step}]
             (let [s (nth ds i)]
               [:section {:class (str "print-page" (when (some? side) " halves"))
                          :style (when-let [t (:theme side)] (theme-vars t))}
                [:div {:class (str "print-slide" (when (title-slide? i s) " title"))}
                 (slide-doc path s)
                 (when (some? (:ask s)) (ask-view unanswered (:ask s)))]
                (when (some? side)
                  [:div {:class (str "print-side " (:kind side))}
                   (if (= "graph" (:kind side))
                     ;; as presenting fits it
                     (let [{:keys [width height]} side
                           k (canvas/fit-scale width height (:width print-half) (:height print-half))]
                       [:img {:src (:svg side) :alt (:path side)
                              :style {:width (str (* k width) "px") :height (str (* k height) "px")}}])
                     (side-body side))])
                ;; where the step stands, as presenting has it
                (when (some? step)
                  [:div {:class "print-steps"} [:span {:class "ps-count"} (:count step)] (:label step)])
                [:div {:class "print-counter"} (str (inc i) " / " n)]]))
           (editor/print-pages (:print st))))))

(def ^:private max-choices-shown 200)

;; the graphs to copy as last drawn: every keystroke in the md text
;; re-renders the page, the list only when what it shows changed
(def ^:private choose-list-cache (atom nil))

(defn- choose-list-view
  "The graphs of `files` matching `query`, each a button copying it —
  the first max-choices-shown of them."
  [files query busy]
  (let [hit @choose-list-cache]
    (if (and (some? hit) (identical? files (:files hit)) (= query (:query hit)) (= busy (:busy hit)))
      (:view hit)
      (let [shown (editor/match-choices files query)
            view [:div
                  (into [:ul {:class "choose-list"}]
                        (map (fn [f]
                               [:li [:button {:class "choose-file" :type "button" :disabled busy :title (str "Copy " f)
                                              :on-click (fn [e] (.stopPropagation e) (start-side! f))}
                                     f]])
                             (take max-choices-shown shown)))
                  (cond (empty? shown) [:p {:class "choose-note"} "No graph matches."]
                        (> (count shown) max-choices-shown)
                        [:p {:class "choose-note"} (str "The first " max-choices-shown " of " (count shown) " — type to narrow.")]
                        :else nil)]]
        (reset! choose-list-cache {:files files :query query :busy busy :view view})
        view))))

(defn- side-choose-view
  "Beside the md page, for a link to a graph not there yet: start it
  empty, or as a copy of one of the served folder's graphs."
  [{:keys [path files truncated query busy error]}]
  [:div {:id "side-choose"}
   [:div {:class "choose-head"}
    [:span {:class "side-path" :title path} path]
    [:span {:class "choose-missing"} "isn't there yet"]
    [:button {:class "side-btn" :type "button" :title "Close" :aria-label "Close"
              :on-click (fn [e] (.stopPropagation e) (swap! side-gen inc) (swap! state assoc :side-choose nil))}
     "×"]]
   [:button {:class "choose-empty" :type "button" :disabled busy
             :on-click (fn [e] (.stopPropagation e) (start-side! nil))}
    "Create an empty graph"]
   (when (some? error) [:div {:class "choose-error"} error])
   (if (empty? files)
     [:p {:class "choose-note"} "No other graphs in the served folder to copy."]
     [:div
      [:p {:class "choose-note"} "or start it as a copy — its :ref paths stay as written:"]
      [:input {:class "choose-filter" :type "search" :placeholder "filter" :value query
               :aria-label "Filter the graphs"
               :on-input (fn [e] (swap! state assoc-in [:side-choose :query] (.. e -target -value)))}]
      (choose-list-view files query busy)
      (when truncated [:p {:class "choose-note"} (str "Only the first " (count files) " graphs are listed.")])])])

(defn- side-view
  "Over the graph beside an md page: its path, a button that opens it
  in full view and one that closes it. Before one is open, a hint where
  it will show — or, for a link to a graph not there yet, how it starts."
  [st]
  (if-let [side (:side st)]
    [:div {:id "side-bar"}
     [:span {:class "side-path" :title side} side]
     (when (and (nil? (:scene st)) (nil? (:error st)))
       [:span {:class "side-loading"} "loading…"])
     [:button {:class "side-btn" :type "button" :title "Open this graph in full view"
               :on-click (fn [e] (.stopPropagation e) (follow-to! side {}))}
      "⤢ full view"]
     [:button {:class "side-btn" :type "button" :title "Close" :aria-label "Close"
               :on-click (fn [e] (.stopPropagation e) (close-side!))}
      "×"]]
    (if-let [c (:side-choose st)]
      (side-choose-view c)
      [:div {:id "side-empty"} "a linked graph opens here"])))

(defn- step-label
  "What step k of state st is called: its name, \"start\" for the file
  as written."
  [st k]
  (if (zero? k) "start" (:name (nth (:steps st) (dec k) nil))))

(defn- ^:async post-step-op!
  "Post step op `op` (add-step, …); true when it took."
  [op]
  (js-await (post-edit! [op]))
  (nil? (:edit-error @state)))

(defn- ^:async add-step!
  "A new step after the one shown, the same state until you edit it —
  shown at once, so what you edit next is its change."
  []
  (let [k (:step @state)]
    (when (js-await (post-step-op! {:op "add-step" :after k}))
      (show-step! (inc k)))))

(defn- ^:async delete-step!
  "Delete step k (> 0), the one shown; the step before it shows."
  [k]
  (when (js/confirm (str "Delete step " k ", \"" (step-label @state k) "\"? Its edits go with it."))
    (reset! tween-from (:scene @state))
    (swap! state assoc :step (dec k) :step-edit nil :step-name nil)
    (when-not (js-await (post-step-op! {:op "delete-step" :step k}))
      (reset! tween-from nil)
      (swap! state assoc :step k))))

(defn- commit-step-name! []
  (let [st @state
        k (:step st)
        nm (some-> (:step-name st) .trim)]
    (swap! state assoc :step-name nil)
    (when (and (pos? k) (some? nm) (not= nm "") (not= nm (step-label st k)))
      (post-step-op! {:op "rename-step" :step k :name nm}))))

(defn- ^:async save-step-edits! []
  (let [st @state]
    (when (js-await (post-step-op! {:op "set-step-edits" :step (:step st) :edits (:text (:step-edit st))}))
      (swap! state assoc :step-edit nil))))

(defn- step-chip [st i]
  [:button {:key (str "step-" i) :type "button"
            :class (str "sb-chip" (when (= i (:step st)) " on") (when (= i (:step-compare st)) " base"))
            :title (cond (= i (:step-compare st)) "Compared with: the old side"
                         (zero? i) "The graph as the file has it, before any step"
                         :else (str "Step " i))
            :on-click (fn [e] (.stopPropagation e) (show-step! i))}
   (when (pos? i) [:span {:class "sb-num"} (str i)])
   (step-label st i)])

(defn- steps-bar
  "Bottom left: the graph's steps, each a state of it — click one to
  see it, animated from the one shown. Editable, + adds a step after
  the shown one, and while a step shows, what you edit is its change;
  its name, its edits as text and delete are below the list."
  [st]
  (let [n (count (or (:states st) []))
        k (:step st)
        editable (current-edit-target-editable? st)]
    (when (or (> n 1) editable)
      [:div {:id "steps-bar" :on-click (fn [e] (.stopPropagation e))}
       [:div {:class "sb-row"}
        [:span {:class "sb-title"} "Steps"]
        (when (> n 1)
          [:button {:type "button" :class "sb-nav" :disabled (zero? k) :title "Previous step"
                    :on-click (fn [_] (show-step! (dec k)))} "◂"])
        (when (> n 1)
          [:button {:type "button" :class "sb-nav" :disabled (>= k (dec n)) :title "Next step"
                    :on-click (fn [_] (show-step! (inc k)))} "▸"])
        (when editable
          [:button {:type "button" :class "sb-add"
                    :title "Add a step after this one: what you edit then is its change, animated when shown"
                    :on-click (fn [_] (add-step!))}
           (if (> n 1) "+" "+ step")])]
       (when (> n 1)
         (into [:div {:class "sb-list"}] (mapv (fn [i] (step-chip st i)) (range n))))
       (when (> n 1)
         (let [c (:step-compare st)]
           [:div {:class "sb-row sb-compare"}
            [:span {:class "sb-hint"} "compare with"]
            (into [:select {:class "sb-select" :aria-label "Compare the step shown with"
                            :title "Show what changes from that step to the one shown"
                            :on-change (fn [e]
                                         (let [v (.. e -target -value)]
                                           (.blur (.-target e))
                                           (compare-steps! (if (= v "") nil (js/Number v)))))}
                   [:option {:value "" :selected (nil? c)} "nothing"]]
                  (mapv (fn [i] [:option {:value (str i) :selected (= i c)}
                                 (str (when (pos? i) (str i " ")) (step-label st i))])
                        (range n)))
            (when (some? c)
              [:button {:type "button" :class "sb-btn" :title "Stop comparing"
                        :on-click (fn [_] (compare-steps! nil))} "×"])]))
       (when (some? (:step-compare st))
         [:div {:class "sb-hint"}
          (str "What changes from " (step-label st (:step-compare st)) " to " (step-label st k)
               " — click a step to compare another. Read-only.")])
       (when (and editable (pos? k))
         [:div {:class "sb-row sb-step"}
          [:input {:class "sb-name" :type "text" :aria-label "Step name"
                   :value (if (some? (:step-name st)) (:step-name st) (step-label st k))
                   :on-input (fn [e] (swap! state assoc :step-name (.. e -target -value)))
                   :on-blur (fn [_] (commit-step-name!))
                   :on-keydown (fn [e]
                                 (case (.-key e)
                                   "Enter" (do (commit-step-name!) (.blur (.-target e)))
                                   "Escape" (do (swap! state assoc :step-name nil) (.blur (.-target e)))
                                   nil))}]
          [:button {:type "button" :class (str "sb-btn" (when (some? (:step-edit st)) " on"))
                    :title "The step's edits as editscript EDN: [path op value]"
                    :on-click (fn [_] (swap! state assoc :step-edit
                                             (when (nil? (:step-edit @state))
                                               {:text (:edits (nth (:steps @state) (dec k)))})))}
           "edits"]
          [:button {:type "button" :class "sb-btn sb-delete" :title "Delete this step"
                    :on-click (fn [_] (delete-step! k))}
           "delete"]])
       (when (and editable (pos? k) (some? (:step-edit st)))
         [:div {:class "sb-edits"}
          [:textarea {:class "sb-edits-text" :spellcheck "false" :value (:text (:step-edit st))
                      :on-input (fn [e] (swap! state assoc-in [:step-edit :text] (.. e -target -value)))
                      :on-keydown (fn [e]
                                    (cond (and (= (.-key e) "Enter") (or (.-ctrlKey e) (.-metaKey e)))
                                          (do (.preventDefault e) (save-step-edits!))
                                          (= (.-key e) "Escape") (swap! state assoc :step-edit nil)))}]
          [:div {:class "sb-row"}
           [:span {:class "sb-hint"} "[path op value] — op :+ add, :- remove, :r replace"]
           [:button {:type "button" :class "sb-btn" :on-click (fn [_] (swap! state assoc :step-edit nil))} "Cancel"]
           [:button {:type "button" :class "sb-btn sb-save" :title "Save (Ctrl+Enter)"
                     :on-click (fn [_] (save-step-edits!))} "Save"]]])
       (when (and editable (pos? k) (nil? (:step-edit st)))
         [:div {:class "sb-hint"} (str "Edits change step " k " — the steps after it build on it.")])])))

(defn- present-steps-view
  "While presenting a graph with steps: back, where you are, and Next."
  [st]
  (let [n (count (or (:states st) []))
        k (:step st)]
    (when (> n 1)
      [:div {:id "present-steps" :on-click (fn [e] (.stopPropagation e))}
       [:button {:type "button" :class "ps-back" :disabled (zero? k) :title "Previous step"
                 :on-click (fn [_] (show-step! (dec k)))} "◂"]
       [:span {:class "ps-label"} [:span {:class "ps-count"} (str (inc k) " / " n)]
        ;; compared with a step: what changes from it to this one
        (when (some? (:step-compare st))
          [:span {:class "ps-from"} (str (step-label st (:step-compare st)) " →")])
        [:span {:class "ps-name"} (step-label st k)]]
       [:button {:type "button" :class "ps-next" :disabled (>= k (dec n)) :title "Next step"
                 :on-click (fn [_] (show-step! (inc k)))} "Next ▸"]])))

(defn- live-view [st]
  (let [page (page? st)
        split (split? st)
        graph (graph-shown? st)
        pres (presenting? st)]
  [:div {:id "root" :class (str (when (some? (:pick st)) "picking")
                                (cond page (str " md-page" (when split " split")
                                                (when pres " presenting")
                                                (when (and pres (or split (some? (:side (:present st))))) " halves")
                                                (when (and split (some? (:selected st))) " inspecting"))
                                      (some? (:md st)) " inspecting md-open"
                                      (some? (:selected st)) " inspecting")
                                (when (arranging? st) " arranging"))}
   (when-not pres (hint-view st))
   (when (and (not page) (nil? (:scene st)) (nil? (:error st)))
     (load-view st))
   (when graph (collapsed-view st))
   (when (and page (some? (:md st)) (not pres)) (side-view st))
   (when-not pres
     [:div {:id "top-center"}
      (trail-view st)
      (when (some? (:graph st)) (legend-view st))])
   (when (:layouting st)
     [:div {:id "layouting"} "re-layouting…"])
   ;; the banner and the controls share the top: the banner takes the room
   ;; left of the controls, so it never covers them (#111); both move left
   ;; of the inspector while one is open
   [:div {:id "top-bar"}
    (banner-view st)
   (if pres
     [:div {:id "top-right"}
      [:button {:id "present-leave" :type "button" :title "Leave the presentation (Esc)"
                :on-click (fn [e] (.stopPropagation e) (leave-present!))}
       "Leave presentation"]]
   ;; one row, so hidden buttons leave no holes
   [:div {:id "top-right"}
    ;; always there and first, so it never shifts the others; disabled
    ;; until an edit keeps the old arrangement
    (when graph
      (let [seeded (boolean (:seeded (:layout st)))]
        [:button {:id "relayout-btn" :type "button" :disabled (not seeded)
                  :title (if seeded
                           "Re-layout: edits kept the old arrangement, run a fresh layout"
                           "Re-layout: the layout is already fresh")
                  :on-click (fn [e] (.stopPropagation e) (relayout! true))}
         "▦"]))
    (when (arrangeable? st)
      (let [on (arranging? st)]
        [:button {:id "arrange-btn" :type "button" :class (if on "on" "")
                  :aria-pressed (if on "true" "false")
                  :title (cond on "Done arranging: dragging pans again"
                               (manual/manual? (:graph st)) "Arrange: drag nodes and boxes, snapped to the grid"
                               :else "Manual layout: place nodes and boxes by hand, snapped to a grid")
                  :on-click (fn [e] (.stopPropagation e) (toggle-arrange!))}
         "✥"]))
    (when (arranging? st)
      [:button {:id "auto-btn" :type "button" :title "Automatic layout: forget where you placed things"
                :on-click (fn [e] (.stopPropagation e) (auto-layout!))}
       "auto"])
    (when (or page (some? (:graph st))) (theme-menu-view (:graph st) (:theme-pref st)))
    (when (current-edit-target-editable? st)
      [:button {:id "undo-btn" :type "button" :title "Undo last edit (Ctrl+Z)"
                :on-click (fn [e] (.stopPropagation e) (post-edit! [{:op "undo"}]))}
       "↶"])
    (when (some? (:scene st))
      [:div {:class "export-anchor"}
       [:button {:id "export-btn" :type "button" :title "Export…"
                 :aria-haspopup "menu" :aria-expanded (if (:export-menu st) "true" "false")
                 :on-click (fn [e] (.stopPropagation e) (swap! state update :export-menu not))}
        "⇩"]
       (when (:export-menu st) (export-menu-view))])
    [:button {:id "help-btn" :type "button" :title "Help"
              :on-click (fn [e] (.stopPropagation e) (toggle-help!))}
     "?"]
    (help-view st)])]
   (canvas-view)
   (when (and (some? (:scene st)) (current-edit-target-editable? st))
     (selection-toolbar st))
   ;; a fork comparison has no steps; a comparison of two steps does
   (when (and graph (some? (:scene st)) (not pres)
              (or (nil? (:compare (:graph st))) (some? (:step-compare st))))
     (steps-bar st))
   (when (and pres (some? (:scene st))) (present-steps-view st))
   (when (some? (:md st)) (if pres (present-panel st) (md-panel st)))
   (when pres (present-side-view st))
   ;; the inspector: beside the graph of an md page too, not beside a docked doc
   (when (and (some? (:selected st)) (or (nil? (:md st)) split))
     (details-view st))
   (when (some? (:player st)) (player-view (:player st)))
   (when (some? (:sketch st)) (sketchpad/view st))]))

(defn- app-view [st]
  (if (some? (:print st))
    (print-view st)
    (live-view st)))

(defn- paint-now! []
  (when-let [canvas-el (js/document.getElementById "canvas")]
    (if-let [s (:scene @state)]
      (canvas/paint! canvas-el s (let [st @state]
                                   (cond (some? (:multi st)) (:ids (:multi st))
                                         (some? (:selected st)) #{(:elk-id (:selected st))}
                                         :else #{})))
      ;; no graph (an md page, a graph that failed): no stale picture either
      (canvas/clear! canvas-el))))

(declare sync-split!)

(defn- rerender! []
  (.clear calc-shown)
  (render app-el (app-view @state))
  (sync-split!)
  (canvas/request-paint!))

;; the md page's column, watched for its width (the window resizing)
(def ^:private observed-panel (atom nil))
(def ^:private panel-observer (js/ResizeObserver. (fn [_] (sync-split!))))

(defn- sync-split!
  "Keep the canvas beside the md page's column: --md-w is the column's
  width, --md-r its right edge, and #canvas-wrap starts where it ends
  while a graph is beside it — so fitting, panning and hits measure the
  graph's own area."
  []
  (let [st @state
        panel (when (page? st) (js/document.getElementById "md-panel"))
        w (if (some? panel) (.-offsetWidth panel) 0)
        left (str (if (split? st) w 0) "px")
        wrap (js/document.getElementById "canvas-wrap")]
    (when-not (identical? panel @observed-panel)
      (.disconnect panel-observer)
      (when (some? panel) (.observe panel-observer panel))
      (reset! observed-panel panel))
    (.setProperty (.-style js/document.documentElement) "--md-w" (str w "px"))
    (.setProperty (.-style js/document.documentElement) "--md-r"
                  (str (if (some? panel) (+ (.-offsetLeft panel) w) 0) "px"))
    (when (not= (.. wrap -style -left) left)
      (set! (.. wrap -style -left) left)
      (canvas/request-paint!))))

(defn- apply-pending-focus!
  "Select the element :pending-focus names (a scene id) once its scene
  item lands: a freshly created node after an edit, or the element a
  URL's focus names after navigating. Only the navigation case
  (:focus-center) pans to it and reports an element that isn't there —
  after an edit the seeded relayout puts the node beside its source,
  and a jump would undo the arrangement staying put. Always clears both
  keys: this is a one-shot request."
  [sc]
  (let [{:keys [pending-focus focus-center]} @state]
    (when (some? pending-focus)
      (let [item (some (fn [it] (when (= (:id it) pending-focus) it)) (:items sc))]
        (if (some? item)
          (do (on-select (item->payload item))
              (when focus-center (canvas/center-on! item)))
          (when focus-center
            (swap! state assoc :nav-error
                   (str "no node or box " (.slice pending-focus 2) " in "
                        (or (graph-file @state) (:path (:graph @state)))))))))
    (swap! state assoc :pending-focus nil :focus-center false)))

(defn- resolve-focus!
  "Turn a :pending-focus that is a link's name for an element (\"#api\",
  \"#web,api\") into its scene id in graph g, and open the boxes around
  it. One g doesn't have is reported and dropped."
  [g]
  (let [pf (:pending-focus @state)]
    (when (and (some? pf) (.startsWith pf "#"))
      (let [el (.slice pf 1)
            id (editor/find-element g el)]
        (if (some? id)
          (let [around (editor/boxes-around g id)]
            (swap! state (fn [st]
                           (assoc st :pending-focus id
                                  :collapsed-boxes (set (remove (fn [b] (contains? around b)) (:collapsed-boxes st)))))))
          (swap! state assoc :pending-focus nil :focus-center false
                 :nav-error (str "no node, box or edge " el " in " (or (graph-file @state) (:path g)))))))))

(defn- show-layout!
  "Show a layout-cache entry: its colors, layout and scene — animated
  from the scene before when the step changed; while presenting, the
  view moves to fit it."
  [{:keys [colors layout placed scene]}]
  (when-let [from @tween-from]
    (reset! tween-from nil)
    (canvas/start-tween! from scene (presenting? @state)))
  (keep-pinned! scene)
  (swap! state (fn [st]
                 (refresh-selection
                  (assoc st :colors colors :layout layout :placed placed :scene scene
                         :layouting false :diff-cursors {})
                  scene)))
  (apply-pending-focus! scene))

(defn ^:async relayout!
  "Layout + scene from the stored graph, with collapsed boxes contracted.
  Colors come from the FULL graph so collapsing never shifts type colors.
  Results are cached per collapsed-set; a result overtaken by a newer
  run (a box toggled meanwhile) is cached but not applied, and one from
  a superseded graph generation (file reloaded mid-flight) is discarded
  entirely (editor/layout-landing).

  A structural change to a collapsed-set that already has a layout (a
  demoted cache entry: the file was edited) runs ELK in interactive mode
  seeded with that layout, so layers and ordering survive the edit. The
  result is tagged :seeded — the tag travels with the layout through the
  cache, reuse and state, and enables the re-layout button. `clean?` runs
  a fresh layout instead, dropping the whole cache so every collapsed
  set is laid out fresh when next shown."
  [& [clean?]]
  ;; a run still in flight from before the clean must not put its
  ;; (seeded) layout back into the cache just dropped
  (when clean?
    (swap! graph-gen inc)
    (.clear layout-cache))
  (let [started {:gen @graph-gen :seq (swap! layout-seq inc)}
        now (fn [] {:gen @graph-gen :seq @layout-seq :key (cache-key (:collapsed-boxes @state))})
        ;; still the newest run, for the graph shown: worth laying out
        live? (fn [] (let [l (editor/layout-landing started (now))] (and (:cache l) (:idle l))))]
    (try
      (let [g0 (:graph @state)
            collapsed (:collapsed-boxes @state)
            ck (cache-key collapsed)
            hit (.get layout-cache ck)]
        (if (and (some? hit) (some? (:scene hit)))
          (do (canvas/fit-view-once! (:scene hit))
              (show-layout! hit))
          (do
            (swap! state assoc
                   :layouting true
                   :load-stage (str "laying out "
                                    (.-length (js/Object.keys (:nodes g0)))
                                    " nodes, " (.-length (:edges g0)) " edges…"))
            (js-await (yield-paint!))
            (let [g (collapse-boxes g0 collapsed)
                  cmap {:node (colors/assign-indices (mapv (fn [n] (:type n))
                                                           (js/Object.values (:nodes g0))))
                        :box (colors/assign-indices (mapv (fn [b] (:type b)) (:boxes g0)))}
                  elk-graph (to-elk g canvas/measure)
                  fp (elk-fingerprint elk-graph)
                  prev (when (some? hit) (:layout hit))
                  positions (when (some? prev) (layout-positions prev))
                  ;; a demoted entry with a matching fingerprint means the
                  ;; reload was attribute-only: the ELK inputs are identical,
                  ;; so reuse its layout and skip the expensive ELK run
                  layout (cond (and (some? prev) (= fp (:fingerprint hit)))
                               prev

                               (and (some? prev) (seedable? elk-graph positions))
                               (assoc (js-await (elk-layout (seed-layout elk-graph positions) live?))
                                      :seeded true)

                               :else (js-await (elk-layout elk-graph live?)))
                  landing (editor/layout-landing (assoc started :key ck) (now))]
              (when (:cache landing)
                (let [placed (if (manual/manual? g) (manual/place layout g) layout)
                      sc (scene/build-scene {:layout placed :graph g :colors cmap :measure canvas/measure})
                      entry {:fingerprint fp :colors cmap :layout layout :placed placed :scene sc}]
                  (when (> (.-size layout-cache) 16) (.clear layout-cache))
                  (.set layout-cache ck entry)
                  (when (:show landing)
                    (canvas/fit-view-once! sc)
                    (show-layout! entry))))
              (when (:idle landing)
                (swap! state assoc :layouting false))))))
      (catch :default e
        (when-not (identical? e superseded)
          (js/console.error "Relayout failed:" e))
        ;; with a diagram on screen the failure isn't blocking: a notice;
        ;; an overtaken run's failure is the newer run's to report, and a
        ;; run for a graph no longer shown has none to report
        (let [landing (editor/layout-landing started (now))]
          (when (:idle landing)
            (swap! state (fn [st]
                           (cond-> (assoc st :layouting false)
                             (:cache landing) (render-error (or (.-message e) (str e))))))))))))

(defn- resolve-edit-target
  "The :edit-target to use for a freshly loaded graph g, given the
  current value. Single-file mode always edits \"new\". In compare
  mode the current target is kept as long as its own editable flag
  (:editable for \"new\", :editable-old for \"old\") is true — the
  user's toggle choice survives every live-reload tick; only when it
  goes stale (that side turned/became a PNG or SVG) do we hop to whichever
  side is still editable, falling back to the unchanged current value
  when neither side is."
  [g current]
  (if (:compare g)
    (let [new-ok (:editable g)
          old-ok (:editable-old g)
          cur-ok (if (= current "old") old-ok new-ok)]
      (if cur-ok
        current
        (cond old-ok "old" new-ok "new" :else current)))
    "new"))

;; "path node version" of the sketches being synced, and of those that
;; failed, which are not tried again
(def ^:private synced (js/Set.))

(defn- ^:async sync-sketches!
  "Write each sketch of graph g, the file as written, that its :sync file
  doesn't hold yet to that file: drawn here, as the server draws nothing."
  [g]
  (doseq [n (js/Object.values (:nodes g))]
    (when-let [{:keys [v format]} (:sync-due n)]
      (let [k (str (:path g) " " (:id n) " " v)]
        (when-not (.has synced k)
          (.add synced k)
          (let [err (try
                      (let [{:keys [svg] cnv :canvas} (canvas/sketch-file (:attrs n) (or (:pictures n) {}) (effective-theme g nil "light") format v)
                            u8 (if (some? svg)
                                 (.encode (js/TextEncoder.) svg)
                                 (let [blob (js-await (js/Promise. (fn [ok] (.toBlob cnv ok "image/png"))))]
                                   (png/embed-text (js/Uint8Array. (js-await (.arrayBuffer blob))) "simpleviz-sketch" v)))
                            out (js-await (.json (js-await (post-json "api/sketch" {:path (:path g) :id (:id n) :v v
                                                                                   :data (png/bytes->base64 u8)}))))]
                        (if (:stale out) nil (:error out)))
                      (catch :default e (or (.-message e) (str e))))]
            (if (some? err)
              (swap! state assoc :notice (str "The sketch of \"" (:name n) "\" was not written to " (:sync (:attrs n)) ": " err))
              (.delete synced k))))))))

(defn ^:async reload!
  "Load the graph of file query `q` (file-query when it was asked) — and
  show it only when the page still shows that file: a side graph closed
  or replaced meanwhile must not land, nor the root's error in its place."
  [q]
  (try
    (when (nil? (:scene @state))
      (swap! state assoc :load-stage "loading graph…"))
    (let [resp (js-await (js/fetch (str "api/graph" q)))
          raw (js-await (with-pictures! (js-await (.json resp))))]
      (cond
        (not= q (file-query)) nil
        (some? (:error raw))
        (do (when (nil? (:graph @state))
              ;; no graph to show (a navigation landed on a broken file):
              ;; back to your theme (or the OS's), which the menu shows again
              (apply-theme! (effective-theme nil (:theme-pref @state) (:theme @state))))
            (swap! state assoc :error (str "Graph error: " (:error raw)) :dismissed-error nil))
        :else
        (let [view0 (view-key (:step @state) (:step-compare @state))
              pending (:pending-step @state)
              states (graph-states raw)
              asked (when (some? pending)
                      (editor/step-view (mapv :name (or (:steps raw) [])) (:step pending) (:compare @state)))
              step (cond (some? (:step asked)) (:step asked)
                         (some? asked) 0
                         :else (min (:step @state) (dec (count states))))
              sc (if (some? asked)
                   (:compare asked)
                   (some-> (:step-compare @state) (min (dec (count states)))))
              cmp (when (and (some? sc) (> (count states) 1)) (js-await (step-graph states step sc)))
              ;; a comparison that fails shows the step itself
              sc (when (and (some? cmp) (nil? (:error cmp))) sc)
              g (if (some? sc) cmp (nth states step))
              first-load? (nil? (:graph @state))]
          (if (or (not= view0 (view-key (:step @state) (:step-compare @state)))
                  (not (identical? pending (:pending-step @state))))
            ;; another step showed, or was asked for, while the comparison
            ;; loaded: load the file again, for that one
            (do (reset! last-mtime nil)
                (tick))
            (do
              (swap! graph-gen inc)
              (demote-layout-cache!)
              (.clear step-caches)
              (when-not (page? @state) (set! (.-title js/document) (format/tab-title g)))
              (apply-theme! (effective-theme g (:theme-pref @state) (:theme @state)))
              (swap! state (fn [st]
                             (assoc st :error nil :graph g :states states :step step :step-compare sc
                                    :pending-step nil
                                    :step-error (if (some? asked)
                                                  (when (some? (:error asked)) (str (graph-file st) (:error asked)))
                                                  (:step-error st))
                                    :steps (mapv (fn [s] {:name (:name s) :edits (:edits s)}) (or (:steps raw) []))
                                    :edit-target (resolve-edit-target g (:edit-target st)))))
              (resolve-focus! g)
              ;; big graphs open as a collapsed overview: all top-level boxes
              ;; start folded, drill in from there (also makes the first ELK
              ;; run cheap). Small graphs open fully expanded. The boxes holding
              ;; a URL's or link's focus stay open, so the focused element has a scene
              ;; item to select (load-nav! clears :graph: every navigation
              ;; comes through here).
              (when (and first-load?
                         (> (.-length (js/Object.keys (:nodes g))) 500))
                (let [pf (:pending-focus @state)
                      keep-open (if (some? pf) (editor/boxes-around g pf) #{})]
                  (swap! state assoc :collapsed-boxes
                         (set (keep (fn [b]
                                      (when (and (nil? (get (:parent-of g)
                                                            (str "b:" (:name b))))
                                                 (not (contains? keep-open (:name b))))
                                        (:name b)))
                                    (:boxes g))))))
              (js-await (relayout!))
              (when (and (:editable g) (nil? (:compare g)) (not (presenting? @state))
                         ;; an export writes its own file only (server/browser.clj)
                         (not (.-simplevizExporting js/window)))
                (js-await (sync-sketches! (first states)))))))))
    (catch :default e
      (js/console.error "Reload failed:" e)
      (reset! last-mtime nil)
      (swap! state assoc :error (str "Render error: " (or (.-message e) (str e)))))))

(defn- ^:async poll-graph!
  "Reload the graph shown when its file changed since the last look —
  unless the page went on to another file while the server answered.
  Runs when the server says the graph changed (connect-watch!)."
  []
  (let [q (file-query)
        mtime (try
                (let [resp (js-await (js/fetch (str "api/version" q)))
                      v (js-await (.json resp))]
                  (:mtime v))
                (catch :default _ nil))]
    ;; a failed look means the server is gone (or restarting); the flag
    ;; clears on the next successful one, so reconnection needs no action
    (when (not= (nil? mtime) (:disconnected @state))
      (swap! state assoc :disconnected (nil? mtime)))
    (when (and (some? mtime) (not= mtime @last-mtime) (= q (file-query)))
      (reset! last-mtime mtime)
      (js-await (reload! q)))))

(defn ^:async tick []
  (cond
    ;; the first load could not ask what the root is: try again
    (and (nil? (:file (:nav @state))) (nil? @root-path))
    (when (some? (js-await (root-path!))) (js-await (load-nav!)))

    ;; an md page (decided by the URL, so a failed open stays one): the
    ;; doc has its own push (poll-md!); this notices the server coming
    ;; back, and retries an open that failed for want of a server; the
    ;; graph beside it reloads like any graph
    (= "md" (editor/doc-kind (shown-path (:nav @state))))
    (if (some? (:side @state))
      (js-await (poll-graph!))
      (let [ok (try (let [resp (js-await (js/fetch "api/root"))]
                      ;; no-store responses aren't automatically drained:
                      ;; an unread heartbeat keeps a Chromium loader alive.
                      (js-await (.text resp))
                      (.-ok resp))
                    (catch :default _ false))
            st @state]
        (when (not= (not ok) (:disconnected st))
          (swap! state assoc :disconnected (not ok)))
        (when (and ok (nil? (:md st)) (nil? (:error st)))
          (js-await (open-page! (shown-path (:nav st)))))))

    :else (js-await (poll-graph!))))

(defn- ^:async load-nav!
  "The URL changed (follow, crumb, browser back) or the page loaded:
  re-read the navigation state, drop everything that belongs to the
  previous file — selection, edits in progress, collapsed boxes, cached
  layouts, the graph itself, the md page — and load what the URL now
  names: an md page or a graph. A docked doc stays open between graphs;
  an md page replaces it (navigate! and on-popstate! saved it), so an
  open that fails leaves no docked doc that would stop tick's retry."
  []
  (let [nav (editor/parse-nav js/location.search)
        md-target? (= "md" (editor/doc-kind (shown-path nav)))]
    (reset! shown-query js/location.search)
    (swap! graph-gen inc)
    (swap! side-gen inc)
    ;; a slide's >> still loading belongs to the page left
    (swap! present-gen inc)
    (swap! state (fn [st]
                   (merge st per-file
                          {:nav nav :pending-focus (:focus nav) :side nil :present nil
                           :compare (or (:compare nav) nil)
                           :md (when-not (or (page? st) md-target?) (:md st))})))
    (.clear layout-cache)
    (reset! last-mtime nil)
    (canvas/refit-next!)
    (let [path (or (:file nav) (js-await (root-path!)))]
      (if (= "md" (editor/doc-kind path))
        (do (js-await (open-page! path))
            ;; the slide the URL presents, else the graph it shows beside
            ;; the page, once the page is there
            (when (some? (:md @state))
              (cond
                (some? (:slide nav)) (js-await (show-slide! (dec (:slide nav))))
                (some? (:side nav)) (do (swap! state assoc :side (:side nav))
                                        (js-await (tick))))))
        (js-await (tick))))))

(defn- ^:async save-before-leaving!
  "Showing root-relative `target` (nil = the root) closes the open doc
  when it is the md page, or when an md page replaces the docked panel:
  save its unsaved text first. True when nothing unsaved is lost."
  [target]
  (let [md (:md @state)
        ;; a session opened on ?file=… has not asked for the root yet
        target (or target (js-await (root-path!)))]
    (if (and (some? md) (or (:page md) (= "md" (editor/doc-kind target))))
      (js-await (save-if-dirty!))
      true)))

(defn- ^:async navigate!
  "Show another file of the served folder: push its query string onto
  the browser history (so back returns here) and load it. A doc that
  would close with unsaved text is saved first; when that fails nothing
  moves and the doc panel shows why. Resolves true when it navigated."
  [query]
  (if (js-await (save-before-leaving! (:file (editor/parse-nav query))))
    (do (js/history.pushState nil "" (str js/location.pathname query))
        (js-await (load-nav!))
        true)
    false))

(defn- post-json [url body]
  (js/fetch url {:method "POST"
                 :headers {"Content-Type" "application/json"}
                 :body (js/JSON.stringify body)}))

(defn- ^:async json-of
  "The JSON body fetch promise `p` resolves to, or {:error `fallback`}
  when the server did not answer."
  [p fallback]
  (try (js-await (.json (js-await p)))
       (catch :default _ {:error fallback})))

(defn- graph-request
  "Request body `body` about the graph shown: with its compare, and its
  root-relative path unless it is the root."
  [body]
  (let [st @state
        f (graph-file st)]
    (cond-> body
      (some? (:compare st)) (assoc :compare (:compare st))
      (some? f) (assoc :path f)
      ;; edits and copies work on the step shown
      (pos? (:step st)) (assoc :step (:step st)))))

(defn- ^:async follow-to!
  "Navigate to root-relative `path` (selecting `focus`, when given), the
  file shown joining the trail. With `create?` the server is first asked
  to create it (an empty graph, with its folders) in case nothing is
  there yet; a failed create, like a path the server refuses, shows as
  the graph error after navigating, with the trail intact to go back.
  A second follow while the first still waits on the server is dropped,
  or it would push the same URL onto the history twice. A link (`link?`)
  shows the target under its own `compare`; a ref, pair or full view
  under the compare of the graph shown (editor/follow-compare)."
  [path {:keys [create? focus link? compare]}]
  (let [st @state
        to (editor/follow-compare path compare (when-not link? (:compare st)))]
    (when-not (:following st)
      (swap! state assoc :following true)
      (try
        (when create?
          (try (js-await (.text (js-await (post-json "api/create" (editor/create-body (:edit-target st) path to)))))
               (catch :default _ nil)))
        (js-await (navigate! (editor/follow-url (current-path st) (:trail (:nav st)) path focus
                                                {:from (when-not (page? st) (:compare st))
                                                 :to to})))
        (finally (swap! state assoc :following false))))))

(defn- replace-query!
  "Show query string `q` in the URL, without a history entry."
  [q]
  (js/history.replaceState nil "" (str js/location.pathname q))
  (reset! shown-query q))

(defn- show-side!
  "Put `side` (root-relative, nil for none) beside the md page, compared
  under `compare` when given: drop the graph shown before, with
  everything that belongs to it, and keep both in the URL without a
  history entry, so a reload shows it again."
  [side & [compare]]
  (let [compare (if (and (some? side) (some? compare)) compare nil)]
    (swap! graph-gen inc)
    ;; an element a link named waits for the graph that link opened
    (swap! state (fn [st] (merge st per-file {:side side :compare compare :pending-focus nil})))
    (.clear layout-cache)
    (reset! last-mtime nil)
    (canvas/refit-next!)
    (replace-query! (editor/with-compare (editor/with-side js/location.search side) compare))))

(defn- ^:async focus-side!
  "Select and center element `el` (as a link names it) of the graph shown
  beside the md page; one still loading does it once it is there."
  [el]
  (swap! state assoc :pending-focus (str "#" el) :focus-center true :nav-error nil)
  (when-let [g (:graph @state)]
    (resolve-focus! g)
    (when (some? (:pending-focus @state)) (js-await (relayout!)))))

(defn- ^:async open-side!
  "Show the graph at root-relative `path` beside the md page, compared
  under `compare` when given, creating it first when `create?` (as
  following a link to it would), at the step a slide's ?step= `step`
  names when given (apply-step!), with element `el` selected when the
  link names one."
  [path create? & [compare step el]]
  (let [st @state]
    (if (and (= path (:side st)) (editor/same-compare? compare (:compare st)))
      (do (when (some? step) (js-await (apply-step! step)))
          (when (some? el) (js-await (focus-side! el))))
      (do (when create?
            (try (js-await (.text (js-await (post-json "api/create" (editor/create-body "new" path compare)))))
                 (catch :default _ nil)))
          (show-side! path compare)
          (when (some? step) (swap! state assoc :pending-step {:step step}))
          (when (some? el) (swap! state assoc :pending-focus (str "#" el) :focus-center true))
          (js-await (tick))))))

(defn- close-side!
  "Close the graph beside the md page; the page takes back its theme."
  []
  (show-side! nil)
  (apply-theme! (effective-theme nil (:theme-pref @state) (:theme @state))))

(defn- ^:async offer-side!
  "A link to the graph at root-relative `path`, in the md page's folder
  or below: show it beside the page when it is there, else offer beside
  the page to start it empty or as a copy of a graph of the served
  folder. Under `compare` (the link's ?compare=) it is checked, and
  created, as that comparison's side — no copies there. `el` is the
  element the link names, or nil."
  [path compare el]
  (let [gen (swap! side-gen inc)
        out (js-await (json-of (js/fetch (str "api/graphs" (editor/with-compare (str "?path=" (js/encodeURIComponent path)) compare)))
                               "the server did not answer"))]
    (cond
      ;; another link was followed, or the page left, meanwhile
      (not= gen @side-gen) nil
      (some? (:error out)) (swap! state assoc :nav-error (:error out))
      (:exists out) (js-await (open-side! path false compare nil el))
      :else (do (when (some? (:side @state)) (close-side!))
                (swap! state assoc :side-choose {:path path :compare compare
                                                 :files (:files out) :truncated (:truncated out)
                                                 :query "" :busy false :error nil})))))

(defn- ^:async start-side!
  "Create the graph the open choice is for — empty, or a copy of
  root-relative `from` — and show it beside the md page."
  [from]
  (let [{:keys [path compare busy]} (:side-choose @state)
        gen @side-gen]
    (when-not busy
      (swap! state assoc-in [:side-choose :busy] true)
      (let [out (js-await (json-of (post-json "api/create"
                                              (cond-> (editor/create-body "new" path compare)
                                                (some? from) (assoc :from from)))
                                   "the server did not answer"))]
        (cond
          (not= gen @side-gen) nil
          (some? (:error out))
          (swap! state update :side-choose
                 (fn [c] (when (some? c) (assoc c :busy false :error (:error out)))))
          :else (js-await (open-side! path false compare)))))))

(defn- ^:async follow-ref!
  "Follow the selection's ref: resolve it against the graph shown and
  follow it, creating it while the file being edited is editable; a
  video plays over the page. A ref
  that climbs above the served folder is refused here with a banner."
  [ref]
  (let [st @state
        target (paths/resolve-ref (:path (:graph st)) ref)]
    (cond
      (nil? target)
      (swap! state assoc :nav-error (str "ref " (pr-str ref) " leaves the served folder"))
      (= "video" (editor/doc-kind target)) (play! target)
      :else
      (js-await (follow-to! target {:create? (and (current-edit-target-editable? st)
                                                  (= "graph" (editor/doc-kind target)))})))))

(defn- play!
  "Play the video at root-relative `path` over the page, until Esc, × or
  a click beside it."
  [path]
  (swap! state assoc :player {:path path :error false}))

(defn- sketch-editable? [st]
  (and (current-edit-target-editable? st) (nil? (:compare (:graph st))) (nil? (:step-compare st))))

(defn- open-sketch!
  "Open the sketch of node `id` over the page — to look at only where
  the graph can't be edited, or two versions show at once."
  [id]
  (sketchpad/open! id (not (sketch-editable? @state))))

(defn- close-player! [] (swap! state assoc :player nil))

(defn- player-view
  "The video playing over the page, or that it can't."
  [{:keys [path error]}]
  [:div {:id "player" :on-click (fn [e]
                                  (.stopPropagation e)
                                  (when (identical? (.-target e) (.-currentTarget e)) (close-player!)))}
   [:div {:class "player-box" :role "dialog" :aria-modal "true" :aria-label path}
    [:div {:class "player-bar"}
     [:span {:class "player-name"} path]
     [:button {:id "player-close" :type "button" :title "Close (Esc)" :aria-label "Close"
               :on-click (fn [_] (close-player!))}
      "×"]]
    (if error
      [:p {:class "player-error"} "No such video, or not one the browser plays."]
      (update (video (file-url path) path "player-video") 1 merge
              {:autoplay true
               :on-error (fn [_] (swap! state update :player (fn [p] (when (some? p) (assoc p :error true)))))
               ;; its keys (space, arrows) are for the video from the start
               :on-render (fn [{:keys [node lifecycle]}] (when (= lifecycle "mount") (.focus node)))}))]])

(defn- working-pairs
  "The pairs of selection payload sel that can be followed."
  [sel]
  (filterv (fn [p] (nil? (:problem p))) (or (:pairs sel) [])))

(defn- flash!
  "Show msg in the hint line above the toolbar for a few seconds."
  [msg]
  (swap! state assoc :flash msg)
  (js/setTimeout (fn [] (when (= msg (:flash @state)) (swap! state assoc :flash nil))) 3000))

(defn- ^:async follow-pair!
  "Open the file on the other end of pair p (a payload :pairs entry,
  :file root-relative) with its element selected and centered; the
  current file joins the trail. Unlike a ref, nothing is created: a
  pair names an element, which an empty graph doesn't have."
  [p]
  (js-await (follow-to! (:file p) {:focus (str (if (= (:kind p) "box") "b:" "n:") (:id p))})))

(defn- ^:async on-popstate!
  "Back or forward moved the URL already: save a doc that would close
  with unsaved text; when that fails, put back the URL of what is shown
  and stay — the doc panel shows why."
  []
  (if (js-await (save-before-leaving! (:file (editor/parse-nav js/location.search))))
    (js-await (load-nav!))
    (js/history.pushState nil "" (str js/location.pathname @shown-query))))

(js/window.addEventListener "popstate" (fn [_] (on-popstate!)))

;; ---- the doc panel (:md-ref) ----

;; bumped by every open and save: a poll that started before is stale
(def ^:private md-gen (atom 0))

(defn- ^:async fetch-doc [path]
  (let [resp (js-await (js/fetch (str "api/text?path=" (js/encodeURIComponent path))))]
    (js-await (.json resp))))

(defn- ^:async root-path!
  "The served root file's root-relative name, nil while the server
  can't be reached."
  []
  (or @root-path
      (try (let [out (js-await (.json (js-await (js/fetch "api/root"))))]
             (reset! root-path (:path out)))
           (catch :default _ nil))))

(defn- ^:async open-page!
  "Show md file `path` as the page: the doc editor, full window. A path
  the server refuses shows as the error banner, the trail intact."
  [path]
  (try
    (let [out (js-await (fetch-doc path))]
      (if (some? (:error out))
        (swap! state assoc :md nil :error (str "Doc error: " (:error out)) :dismissed-error nil)
        (do (swap! md-gen inc)
            (apply-theme! (effective-theme nil (:theme-pref @state) (:theme @state)))
            (set! (.-title js/document) (str (format/basename path) " — simpleviz"))
            (swap! state assoc :error nil :disconnected false
                   :md (editor/adopt-doc {:path path :page true :full false :saving false
                                          :editing (not (:exists out))} out))
            (focus-md-start!))))
    (catch :default _
      (swap! state assoc :disconnected true))))

(defn- focus-md! []
  (when-let [el (js/document.getElementById "md-text")] (.focus el)))

(defn- focus-md-start!
  "Focus a doc just opened at its start: the swap that adopted it has
  rendered the textarea, whose value — set as a property — left the
  caret at the end, where focusing would scroll. Vi mode starts over in
  normal mode."
  []
  (swap! state update :vim vim/fresh)
  (when-let [el (js/document.getElementById "md-text")]
    (vim-select! el 0)
    (.focus el {:preventScroll true})
    (set! (.-scrollTop el) 0)))

;; ---- vi mode in the doc's text (simpleviz.vim) ----

(defn- vim-select!
  "Put the textarea's selection where vi mode shows caret p: a block on
  its char in normal mode, the range in visual mode — a plain caret with
  vi mode off."
  [el p]
  (let [[a b] (if (:vi-pref @state) (vim/selection (:vim @state) (.-value el) p) [p p])]
    (.setSelectionRange el a b)))

(defn- vim-effect!
  "A vi command line's effect: :w saves; :q closes the doc panel, or
  shows an md page read; :wq both — closing saves anyway, a page reads
  only when its save went through; :q! first puts back the text last
  loaded or saved, so nothing is left to save."
  [effect]
  (let [page (:page (:md @state))]
    (when (= effect "discard")
      (swap! state update :md (fn [md] (assoc md :text (:saved md)))))
    (case effect
      "save" (save-md!)
      ("close" "discard") (if page (toggle-md-edit!) (close-md!))
      "save-close" (if page
                     (-> (save-md!) (.then (fn [ok] (when ok (toggle-md-edit!)))))
                     (close-md!))
      nil)))

(defn- vim-key!
  "The doc text's keydown with vi mode on: vim/press takes the key or
  leaves it to the textarea. Ctrl, Cmd and Alt keys stay the page's
  (Ctrl+S saves), but Ctrl+R, which redoes."
  [e]
  (when (:vi-pref @state)
    (let [k (cond (and (.-ctrlKey e) (not (or (.-metaKey e) (.-altKey e))) (= "r" (.-key e))) "C-r"
                  (or (.-metaKey e) (.-isComposing e)) nil
                  ;; AltGr (Ctrl+Alt on Windows) and Option on a Mac type characters
                  (and (.-altKey e) (= 1 (.-length (.-key e)))) (.-key e)
                  (or (.-ctrlKey e) (.-altKey e)) nil
                  :else (.-key e))
          el (.-currentTarget e)]
      (when (some? k)
        (let [r (vim/press (:vim @state) {:text (.-value el) :pos (.-selectionStart el)} k)]
          (when (:handled r)
            (.preventDefault e)
            (.stopPropagation e)
            (swap! state (fn [st] (cond-> (assoc st :vim (:vs r))
                                    (not= (:text r) (.-value el)) (assoc-in [:md :text] (:text r)))))
            (vim-select! el (:pos r))
            (scroll-to-caret! el (:pos r))
            (when-let [fx (:effect r)] (vim-effect! fx))))))))

(defn- vim-before-input!
  "Outside insert mode only vi keys change the text: a paste, a dropped
  text or the browser's own undo would replace the block caret's char."
  [e]
  (when (and (:vi-pref @state) (not= "insert" (:mode (:vim @state))))
    (.preventDefault e)))

(defn- vim-mouse!
  "A click in the doc text leaves visual mode and puts the block where it
  landed; a drag keeps its selection, insert mode its caret."
  [e]
  (let [el (.-currentTarget e)]
    (when (:vi-pref @state)
      (swap! state update :vim vim/interrupt)
      (when (= (.-selectionStart el) (.-selectionEnd el))
        (vim-select! el (.-selectionStart el))))))

(defn- toggle-vi!
  "Turn vi mode on or off for every doc, kept with your choices."
  []
  (let [on (not (:vi-pref @state))]
    (save-pref! {:vi (if on "on" "")})
    (swap! state assoc :vi-pref on :vim (vim/fresh (:vim @state)))
    (when-let [el (js/document.getElementById "md-text")]
      (.focus el {:preventScroll true})
      (vim-select! el (.-selectionStart el)))))

(defn- format-md!
  "Tidy the doc's text (markdown/tidy), undoable: in vi mode by u, else
  by the browser's own undo, as the text goes in like typed."
  []
  (when-let [el (js/document.getElementById "md-text")]
    (let [t (.-value el)
          t2 (markdown/tidy t)
          p (markdown/tidy-caret t t2 (.-selectionStart el))
          top (.-scrollTop el)]
      (when (not= t t2)
        (.focus el {:preventScroll true})
        (if (:vi-pref @state)
          (swap! state (fn [st] (-> st
                                    (update :vim vim/replaced t (.-selectionStart el))
                                    (assoc-in [:md :text] t2))))
          (do (.setSelectionRange el 0 (count t))
              ;; fires input, which takes the text into the state
              (when-not (js/document.execCommand "insertText" false t2)
                (swap! state assoc-in [:md :text] t2))))
        (vim-select! el p)
        (set! (.-scrollTop el) top)))))

(defn- ^:async save-md!
  "Write the open doc; `overwrite?` saves over the version the conflict
  banner found on disk instead of the one the edit started from.
  Resolves true when the file now holds the text sent — trivially when
  nothing is unsaved in an existing file. The text sent becomes :saved,
  so typing during the save stays unsaved."
  [& [overwrite?]]
  (let [md (:md @state)]
    (cond
      (nil? md) true
      (and (not overwrite?) (:exists md) (not (editor/md-dirty? md))) true
      (:saving md) false
      :else
      (let [text (:text md)
            base (if overwrite? (:version (:conflict md)) (:base md))]
        (swap! state assoc-in [:md :saving] true)
        (try
          (let [resp (js-await (post-json "api/text/save"
                                          {:path (:path md)
                                           :text (editor/to-disk text (:crlf md))
                                           :base (or base nil)}))
                out (js-await (.json resp))]
            (swap! md-gen inc)
            (swap! state update :md editor/save-result (:path md) text out)
            (and (nil? (:error out)) (some? (:version out))))
          (catch :default _
            (swap! state update :md editor/save-result (:path md) text
                   {:error "save failed: not connected"})
            false))))))

(defn- ^:async save-if-dirty!
  "Close and switch save only unsaved text: an untouched new file is
  not created (an explicit Save does create it). Resolves true when
  nothing is left unsaved."
  []
  (if (editor/md-dirty? (:md @state))
    (js-await (save-md!))
    true))

(defn- ^:async open-md!
  "Open the doc the selection's :md-ref names in the panel; the doc
  open before is saved first and stays open when that fails."
  [sel]
  (let [st @state
        {:keys [path error]} (or (editor/md-target (:path (:graph st)) sel) {})]
    (cond
      (some? error) (swap! state assoc :nav-error error)
      (nil? path) nil
      ;; beside an md page the doc takes the page's place
      (split? st) (js-await (follow-to! path {}))
      (= path (:path (:md st))) (focus-md!)
      (js-await (save-if-dirty!))
      (try
        (let [out (js-await (fetch-doc path))]
          (if (some? (:error out))
            (swap! state assoc :nav-error (str "Can't open " path ": " (:error out)))
            (do (swap! md-gen inc)
                (swap! state assoc :md (editor/adopt-doc {:path path :full false :saving false} out))
                (focus-md-start!))))
        (catch :default _
          (swap! state assoc :nav-error (str "Can't open " path ": not connected")))))))

(defn- ^:async close-md! []
  (when (js-await (save-if-dirty!))
    (swap! state assoc :md nil)))

(defn- take-disk!
  "Show the fetched doc, keeping the caret at its offset (clamped)."
  [fetched]
  (let [el (js/document.getElementById "md-text")
        focused? (and (some? el) (= el (.-activeElement js/document)))
        pos (when focused? (.-selectionStart el))]
    (swap! state update :md editor/adopt-doc fetched)
    (let [t (:text (:md @state))
          p (min (or pos 0) (.-length t))]
      (swap! state update :vim vim/reloaded t p)
      (when focused? (vim-select! el p)))))

(defn- ^:async poll-md!
  "The check of the open doc when the server says it changed on disk
  (connect-watch!): take a changed disk text when nothing
  is unsaved, flag a conflict when something is. Skipped while a save
  runs; a result that a save or open overtook is dropped."
  []
  (let [md (:md @state)
        gen @md-gen]
    (when (and (some? md) (not (:saving md)))
      (let [out (try (js-await (fetch-doc (:path md))) (catch :default _ nil))
            cur (:md @state)]
        (when (and (some? out) (some? cur) (= gen @md-gen)
                   (= (:path cur) (:path md)) (not (:saving cur)))
          (if (some? (:error out))
            (swap! state assoc-in [:md :error] (:error out))
            (case (editor/poll-outcome cur out)
              "take" (take-disk! out)
              "gone" (swap! state update :md editor/gone-doc)
              "conflict" (swap! state update :md assoc :error "changed on disk"
                                :conflict {:text (:text out) :version (:version out)
                                           :exists (:exists out)})
              nil)))))))

;; ---- live reload: the server pushes what changed on disk ----

(def ^:private watch-socket (atom nil))

;; the watch set the server last heard on this socket, as sent
(def ^:private sent-watch (atom nil))

(defn- send-watch!
  "Tell the server what this page shows that can change on disk — its
  graph, its doc — when that is not what it last heard. It answers with
  the current state of each, then with every change."
  []
  (let [ws @watch-socket
        w (js/JSON.stringify {:graph (file-query) :md (:path (:md @state))})]
    (when (and (some? ws) (= 1 (.-readyState ws)) (not= w @sent-watch))
      (reset! sent-watch w)
      (.send ws w))))

(defn- connect-watch!
  "Open the socket the server pushes changes on. A graph change runs
  tick, a doc change poll-md!; the socket closing means the server is
  gone, and it reconnects each second until it is back."
  []
  ;; beside the page, below the server's token, whatever the page's file name
  (let [url (js/URL. "api/watch" js/location.href)
        _ (set! (.-protocol url) (if (= "https:" js/location.protocol) "wss:" "ws:"))
        ws (js/WebSocket. url)]
    (reset! watch-socket ws)
    (set! (.-onopen ws) (fn [_] (reset! sent-watch nil) (send-watch!)))
    (set! (.-onmessage ws)
          (fn [e]
            (case (.-kind (js/JSON.parse (.-data e)))
              "graph" (tick)
              "md" (poll-md!)
              nil)))
    (set! (.-onclose ws)
          (fn [_]
            (reset! watch-socket nil)
            (when-not (:disconnected @state)
              (swap! state assoc :disconnected true))
            (js/setTimeout connect-watch! 1000)))))

;; ---- presenting the md page ----

(defn- drop-side!
  "No graph beside the page: close the one shown, else drop a side the
  URL may still name (a slide that changed since, a hand-made URL)."
  []
  ;; a graph choice beside the page goes too: a slide takes the room
  (swap! state assoc :side-choose nil)
  (if (some? (:side @state))
    (close-side!)
    (replace-query! (editor/with-compare (editor/with-side js/location.search nil) nil))))

(defn- ^:async export-kind
  "\"image\" when the .png or .svg at root-relative `path` is a plain
  picture, else \"graph\" — a failure then shows as the graph's error."
  [path compare]
  (try (let [out (js-await (.json (js-await (js/fetch (str "api/graph" (editor/with-compare (str "?file=" (js/encodeURIComponent path)) compare))))))]
         (if (= true (:image out)) "image" "graph"))
       (catch :default _ "graph")))

(defn- ^:async side-of
  "What `>> dest` on a slide of the md page at `md-path` shows: {:kind
  \"graph\"|\"md\"|\"image\"|\"video\" :path root-relative}, or {:kind \"error\"
  :text why} when it can't. A graph is compared under `compare`."
  [md-path dest compare]
  (let [{:keys [path error]} (editor/link-target md-path dest)
        kind (when (some? path) (slides/side-kind path))]
    (cond (some? error) {:kind "error" :text error}
          (nil? kind) {:kind "error" :text (str dest " — not a graph, an md file, an image or a video")}
          (= kind "export") {:kind (js-await (export-kind path compare)) :path path}
          :else {:kind kind :path path})))

(defn- ^:async show-md-side!
  "Fetch the md file of slide side `side` into it, unless slide change
  `gen` was overtaken."
  [side gen]
  (let [out (try (js-await (fetch-doc (:path side)))
                 (catch :default _ {:error "not connected"}))]
    (when (= gen @present-gen)
      (swap! state assoc-in [:present :side]
             (cond (some? (:error out)) {:kind "error" :text (str (:path side) ": " (:error out))}
                   (not (:exists out)) {:kind "error" :text (str "no such file: " (:path side))}
                   :else (assoc side :text (:text out)))))))

(defn- loads-video
  "A promise that resolves once the browser has read what the video at
  `src` is, and rejects when it can't play it."
  [src]
  (js/Promise. (fn [ok fail]
                 (let [v (js/document.createElement "video")
                       done (fn [f] (fn [e] (.removeAttribute v "src") (.load v) (f e)))]
                   (.addEventListener v "loadedmetadata" (done ok) {:once true})
                   (.addEventListener v "error" (done fail) {:once true})
                   (set! (.-preload v) "metadata")
                   (set! (.-src v) src)))))

(defn- ^:async check-picture!
  "Load the picture or video of slide side `side`: one that won't load
  shows why instead, unless slide change `gen` was overtaken."
  [{:keys [kind path]} gen]
  (try (if (= kind "video")
         (js-await (loads-video (file-url path)))
         (let [img (js/Image.)]
           (set! (.-src img) (file-url path))
           (js-await (.decode img))))
       (catch :default _
         (when (= gen @present-gen)
           (swap! state assoc-in [:present :side] (no-picture kind path))))))

(defn- ^:async load-answers!
  "Take the answers to the questions of the md page presented from its
  answers file (talk.md's talk.answers.edn)."
  []
  (let [path (:path (:md @state))
        out (js-await (json-of (js/fetch (str "api/answers?path=" (js/encodeURIComponent path))) "not connected"))]
    (swap! state assoc
           :answers (if (some? (:answers out)) (:answers out) {})
           :unsaved {}
           :answer-error (if (some? (:error out)) (str "Answers not read: " (:error out)) nil))))

;; answers go to the server one at a time, in the order given: two quick
;; clicks on a ?? must not land in the file the other way round
(def ^:private answer-queue (atom (js/Promise.resolve nil)))

(defn- ^:async post-answer!
  "Write answer `body` into the deck's answers file. The page keeps the
  answer either way — a ??? stays locked, the deck goes on — and every
  slide says which answers are not in the file yet."
  [body]
  (let [out (js-await (json-of (post-json "api/answers" body) "not connected"))]
    (swap! state update :unsaved
           (fn [m] (if (some? (:error out)) (assoc m (:id body) (:error out)) (dissoc m (:id body)))))))

(defn- save-answer!
  "Answer question `a` with its choice `num`: in the page at once, then,
  after the answers before it, in the deck's answers file."
  [a num]
  (let [entry {:answer (:text (nth (:choices a) num)) :num num}
        body (assoc entry :path (:path (:md @state)) :id (:id a))]
    (swap! state assoc-in [:answers (:id a)] entry)
    ;; one save that throws must not stop the ones after it
    (swap! answer-queue (fn [p] (let [f (fn [_] (post-answer! body))] (.then p f f))))))

(defn- pick!
  "Choice `num` of question `a` clicked: a ?? takes it as the answer, a
  ??? holds it until Submit — and, once submitted, ignores clicks."
  [a num]
  (cond (not (:submit a)) (save-answer! a num)
        (some? (slides/answer (:answers @state) (:id a))) nil
        :else (swap! state update :present assoc :draft num)))

(defn- submit!
  "Submit the choice held for ??? question `a`: it is the answer now."
  [a]
  (let [num (:draft (:present @state))]
    (when (some? num)
      (swap! state update :present dissoc :draft :blocked)
      (save-answer! a num))))

(defn- slide-compare
  "The compare the graph slide `s`'s >> names shows under."
  [s]
  (editor/follow-compare (str (:side s)) (:side-compare s) nil))

(defn- slide-step
  "The step of its graph slide `s`'s >> names (its ?step=), nil for none."
  [s]
  (when (= "graph" (slides/side-kind (str (:side s)))) (:side-step s)))

(defn- ^:async show-slide!
  "Present slide i of the md page, clamped to the deck: keep its number
  in the URL (no history entry) and show what its >> names beside it — a
  graph as the side graph, an md file or a picture in the canvas's
  place. A slide with the same >> as the one before (path, compare and
  step) keeps it as it is; one on the same graph at another step moves
  it there, animated. Starting to present reads the deck's answers
  first."
  [i]
  (when (nil? (:present @state)) (js-await (load-answers!)))
  (let [st @state
        ds (deck st)
        i (max 0 (min i (dec (count ds))))
        dest (:side (nth ds i nil))
        compare (slide-compare (nth ds i nil))
        step (slide-step (nth ds i nil))
        same-side? (and (some? (:present st)) (= dest (:dest (:present st)))
                        (editor/same-compare? compare (:compare (:present st))))
        same? (and same-side? (= step (:step (:present st))))]
    (replace-query! (editor/with-slide js/location.search (inc i)))
    (swap! state assoc :present {:slide i :dest dest :compare compare :step step
                                 :side (when same-side? (:side (:present st)))})
    ;; the same >> stays — and so does a load of it still under way
    (cond
      same? nil
      ;; the graph beside the slide before, at the step this one names
      (and same-side? (some? dest) (= (:side st) (:path (editor/link-target (:path (:md st)) dest))))
      (js-await (apply-step! step))
      :else
      (let [gen (swap! present-gen inc)
            side (when (some? dest) (js-await (side-of (:path (:md st)) dest compare)))]
        (when (= gen @present-gen)
          (if (= "graph" (:kind side))
            (js-await (open-side! (:path side) false compare step))
            (do (drop-side!)
                (swap! state assoc-in [:present :side] side)
                (case (:kind side)
                  "md" (js-await (show-md-side! side gen))
                  ("image" "video") (js-await (check-picture! side gen))
                  nil))))))))

(defn- leave-present!
  "Back to the md page, the slide's side closed."
  []
  (swap! present-gen inc)
  (swap! state assoc :present nil :selected nil)
  (drop-side!)
  (replace-query! (editor/with-slide js/location.search nil)))

;; the text presented changed (taken from disk): show the slide again when
;; its >> changed or it is gone
(add-watch state :present
  (fn [_ _ old new]
    (when (and (presenting? new) (not= (:text (:md old)) (:text (:md new))))
      (let [{:keys [slide dest compare step]} (:present new)
            ds (deck new)
            s (nth ds slide nil)]
        (when (or (>= slide (count ds)) (not= dest (:side s))
                  (not (editor/same-compare? compare (slide-compare s)))
                  (not= step (slide-step s)))
          (show-slide! slide))))))

(defn- present-key!
  "A key while presenting: → ↓ space and Page Down step forward, ← ↑ and
  Page Up back, Home and End jump to the ends — forward never past a ???
  waiting for its Submit; Esc closes the inspector, else leaves. Space
  on a focused choice or Submit presses it, on a video plays it. Other keys do nothing."
  [e]
  (let [st @state
        ds (deck st)
        i (:slide (:present st))
        to (case (.-key e)
             ("ArrowRight" "ArrowDown" "PageDown" " ") (inc i)
             ("ArrowLeft" "ArrowUp" "PageUp") (dec i)
             "Home" 0
             "End" (dec (count ds))
             nil)]
    (cond
      (and (= (.-key e) " ") (some? (.-activeElement js/document))
           (some? (.closest (.-activeElement js/document) "#present-slide button, video")))
      nil
      (some? to) (let [to (max 0 (min to (dec (count ds))))
                       land (slides/stop-at ds (:answers st) i to)]
                   (.preventDefault e)
                   (if (and (= land i) (> to i))
                     (swap! state update :present assoc :blocked true)
                     (show-slide! land)))
      (= (.-key e) "Escape") (if (some? (:selected st)) (on-select nil) (leave-present!))
      :else nil)))

;; the open doc's links, re-scanned 150 ms after the text stops changing
(def ^:private md-links (atom {:path nil :text nil :links []}))
(def ^:private parse-timer (atom nil))
(def ^:private measure-queued (atom false))
(def ^:private observed-ta (atom nil))
;; the text the gutter last measured, and each of its lines' top by the
;; line's start offset — nil while a measure is queued, as the layout
;; it was measured in may be gone
(def ^:private line-tops (atom nil))

(defn- mirror-el
  "The hidden div that lays doc text out the way the textarea wraps it —
  outside the app root, so rendering never touches its children."
  []
  (or (js/document.getElementById "md-mirror")
      (let [d (js/document.createElement "div")]
        (set! (.-id d) "md-mirror")
        (.setAttribute d "aria-hidden" "true")
        (.appendChild js/document.body d)
        d)))

(defn- style-mirror!
  "The mirror, emptied and styled and sized like textarea ta."
  [ta]
  (let [mirror (mirror-el)
        cs (js/getComputedStyle ta)]
    (doseq [p ["fontFamily" "fontSize" "fontWeight" "lineHeight" "letterSpacing" "tabSize"
               "paddingTop" "paddingRight" "paddingBottom" "paddingLeft"]]
      (aset (.-style mirror) p (aget cs p)))
    (set! (.. mirror -style -width) (str (.-clientWidth ta) "px"))
    (set! (.-textContent mirror) "")
    mirror))

(defn- scroll-to-caret!
  "Scroll textarea ta so caret p shows — setting the selection doesn't:
  p's top, laid out in the mirror, and a line below it inside the view.
  When the gutter measured this very text, only p's own line is laid
  out, below its measured top, not all the text before it."
  [ta p]
  (let [text (.-value ta)
        start (vim/line-start text p)
        lt @line-tops
        line-top (when (= text (:text lt)) (.get (:tops lt) start))
        from (if (some? line-top) start 0)
        mirror (style-mirror! ta)
        mark (js/document.createElement "span")
        cs (js/getComputedStyle ta)]
    (.appendChild mirror (js/document.createTextNode (subs text from p)))
    (set! (.-textContent mark) "\u200b")
    (.appendChild mirror mark)
    (let [pad-top (js/parseFloat (.-paddingTop cs))
          pad-bottom (js/parseFloat (.-paddingBottom cs))
          top (if (some? line-top) (+ line-top (- (.-offsetTop mark) pad-top)) (.-offsetTop mark))
          h (.-offsetHeight mark)
          view (.-scrollTop ta)]
      ;; near the top the span's half-leading would leave a sliver
      (cond (< (- top pad-top) view) (set! (.-scrollTop ta) (if (< top (* 2 pad-top)) 0 (- top pad-top)))
            (> (+ top h pad-bottom) (+ view (.-clientHeight ta)))
            (set! (.-scrollTop ta) (- (+ top h pad-bottom) (.-clientHeight ta)))))))

(defn- sync-gutter-scroll!
  "Scroll the gutter and the colored text with the textarea; the colored
  text ends where the textarea's scrollbar starts, so both wrap alike."
  []
  (when-let [ta (js/document.getElementById "md-text")]
    (when-let [g (js/document.getElementById "md-gutter")]
      (set! (.-scrollTop g) (.-scrollTop ta)))
    (when-let [h (js/document.getElementById "md-hl")]
      (set! (.. h -style -right) (str (- (.-offsetWidth ta) (.-clientWidth ta)) "px"))
      (set! (.-scrollTop h) (.-scrollTop ta)))))

(declare queue-measure!)

(def ^:private resize-observer
  (js/ResizeObserver. (fn [_] (queue-measure!))))

(defn- measure-gutter!
  "Place the » markers: each logical line of the text is a block in the
  mirror, styled and sized like the textarea, and a marker sits at its
  line's block top. Each mark also carries its tooltip and whether its
  one link leaves the served folder, so rendering doesn't resolve links."
  []
  (reset! measure-queued false)
  (let [ta (js/document.getElementById "md-text")
        md (:md @state)]
    (when (and (some? ta) (some? md))
      (when-not (identical? ta @observed-ta)
        (.disconnect resize-observer)
        (.observe resize-observer ta)
        (reset! observed-ta ta))
      (let [mirror (style-mirror! ta)
            lines (.split (:text md) "\n")]
        (doseq [ln lines]
          (let [d (js/document.createElement "div")]
            (set! (.-textContent d) (if (= ln "") "​" ln))
            (.appendChild mirror d)))
        (let [kids (.-children mirror)
              n (.-length kids)
              tops (let [m (js/Map.)]
                     (loop [i 0 start 0]
                       (if (< i n)
                         (do (.set m start (.-offsetTop (aget kids i)))
                             (recur (inc i) (+ start (.-length (aget lines i)) 1)))
                         m)))
              marks (vec (keep (fn [m]
                                 (when (<= (:line m) n)
                                   (let [ls (:links m)
                                         one (= 1 (count ls))]
                                     (assoc m
                                            :top (.-offsetTop (aget kids (dec (:line m))))
                                            :bad (and one (some? (:error (editor/link-target (:path md) (:dest (first ls))))))
                                            :title (if one (editor/link-title (:path md) (first ls))
                                                       (str (count ls) " links"))))))
                               (editor/line-markers (:links @md-links))))
              height (max (.-scrollHeight mirror) (.-scrollHeight ta))]
          (reset! line-tops {:text (:text md) :tops tops})
          ;; the gutter sits in the text's right padding, left of its scrollbar
          (swap! state assoc :md-marks {:marks marks :height height
                                        :scrollbar (- (.-offsetWidth ta) (.-clientWidth ta))})
          (sync-gutter-scroll!))))))

(defn- queue-measure!
  "Measure the gutter on the next frame, once however often asked."
  []
  (reset! line-tops nil)
  (when-not @measure-queued
    (reset! measure-queued true)
    (js/requestAnimationFrame (fn [_] (measure-gutter!)))))

(defn- reparse-links!
  "Scan the open doc's links: now when `now?` (another doc), else 150 ms
  after the last change; then re-measure."
  [now?]
  (some-> @parse-timer js/clearTimeout)
  (let [run (fn []
              (let [md (:md @state)]
                (reset! md-links {:path (:path md) :text (:text md)
                                  :links (if (some? md) (mdlinks/links (:text md)) [])})
                (queue-measure!)))]
    (if now? (run) (reset! parse-timer (js/setTimeout run 150)))))

;; keep links and markers in step with the open doc, however it changed
;; (typing, a doc taken from disk, open, close, dock ↔ page ↔ fullscreen)
(add-watch state :md-gutter
  (fn [_ _ old new]
    (let [o (:md old) n (:md new)]
      (cond
        (not= (:path o) (:path n)) (do (when (nil? n) (swap! state assoc :md-marks nil :link-menu nil))
                                       (reparse-links! true))
        ;; typing: measure once, after the debounced scan, against fresh links
        (not= (:text o) (:text n)) (reparse-links! false)
        (or (not= (:page o) (:page n)) (not= (:full o) (:full n)) (not= (:editing o) (:editing n)))
        (queue-measure!)))))

(defn- ^:async follow-link!
  "Follow link l (an mdlinks/links entry) of the open doc: its
  destination resolves against the doc's own path; the page shown joins
  the trail. An .edn target is first created as an empty graph when
  missing (from the md page always, from the docked panel when the
  graph shown is editable) — as follow ref does. A graph shows under
  the link's ?compare=, and with its #element selected, when it has
  them."
  [l]
  (let [st @state
        md (:md st)
        {:keys [path kind error]} (editor/link-target (:path md) (:dest l))]
    (swap! state assoc :link-menu nil)
    (cond
      (some? error) (swap! state assoc :nav-error error)
      (= kind "video") (play! path)
      ;; the md page shows a graph beside it rather than leaving; one
      ;; of its own folder that isn't there yet may start as a copy
      (and (:page md) (= kind "graph"))
      (let [c (editor/follow-compare path (:compare l) nil)]
        (if (and (editor/downstream-graph? (:path md) path)
                 (not (and (= path (:side st)) (editor/same-compare? c (:compare st)))))
          (js-await (offer-side! path c (:element l)))
          (js-await (open-side! path (.endsWith (.toLowerCase path) ".edn") c nil (:element l)))))
      :else
      (js-await (follow-to! path {:create? (and (= kind "graph") (.endsWith (.toLowerCase path) ".edn")
                                                (or (:page md) (current-edit-target-editable? st)))
                                  :focus (when (some? (:element l)) (str "#" (:element l)))
                                  :link? true :compare (:compare l)})))))

(defn- ^:async post-edit!
  "POST ops to the edit target — or to `file` (\"old\"/\"new\") when given."
  [ops & [file]]
  (let [resp (js-await (post-json "api/edit"
                                  (graph-request (editor/edit-body (or file (:edit-target @state)) ops))))
        out (js-await (.json resp))]
    (if (some? (:error out))
      ;; a failed edit invalidates any pending-focus jump that was armed
      ;; for it (e.g. add-connected-ops on a duplicate id) — relayout!,
      ;; the only place that consumes/clears :pending-focus, never runs
      ;; on this path, so it must be cleared here or it lingers and can
      ;; fire a stray on-select on some later, unrelated
      ;; relayout if that id ever comes to exist.
      (swap! state assoc :edit-error (:error out) :pending-focus nil)
      (do (swap! state assoc :edit-error nil :editing nil)
          (js-await (tick))))))

(defn- ^:async convert-kind!
  "Post `op`, which turns the selected node into a box or back, and
  select it under its new scene id `new-elk` once the reload lands — in
  place, as the layout keeps it where it was."
  [new-elk op]
  (swap! state assoc :pending-focus new-elk :focus-center false)
  (js-await (post-edit! [op])))

(defn- rename-cache-key
  "Cache key k with collapsed box `old` called `new`, unchanged otherwise."
  [k old new]
  (let [names (if (= k "") [] (.split k "|"))]
    (if (some (fn [n] (= n old)) names)
      (cache-key (mapv (fn [n] (if (= n old) new n)) names))
      k)))

(defn- rename-cached-layouts!
  "Every cached layout now calls element `old` `new`, so the seeded
  relayout after a rename finds it placed instead of treating it as new.
  For a box, `box-names` [old-name new-name] also re-keys the entries
  of collapsed sets that contain it."
  [old new box-names]
  (doseq [k (js/Array.from (.keys layout-cache))]
    (let [e (.get layout-cache k)
          e' (if (some? (:layout e))
               (assoc e :layout (rename-layout-ids (:layout e) old new))
               e)
          k' (if-let [[o n] box-names] (rename-cache-key k o n) k)]
      (when (not= k k') (.delete layout-cache k))
      (.set layout-cache k' e'))))

(defn- rename-collapsed! [old new]
  (swap! state update :collapsed-boxes
         (fn [s] (if (contains? s old) (-> s (disj old) (conj new)) s))))

(defn- ^:async rename!
  "Rename the selected node or box to `to`: keep its place in the layout
  and re-select it under the new id once the reload lands. An empty or
  unchanged id just closes the field. The client-side bookkeeping is
  done up front (the reload runs inside post-edit!) and rolled back when
  the edit fails or the request never returns.
  `with` (or nil) rides another edit along: its :ops go into the same
  batch ahead of the rename, and on failure the field it came from
  (:field, with :text — omit to reopen nothing) reopens instead of the
  id field. Nothing reopens when the selection moved on meanwhile: the
  field would land on the other element seeded with this one's text."
  [sel tgt to with]
  (let [to (.trim to)
        old-id (:id tgt)
        old-elk (:elk-id sel)
        new-elk (str (.slice old-elk 0 2) to)
        box? (= (:kind sel) "box")]
    (if (or (= to "") (= to old-id))
      (swap! state assoc :editing nil)
      (do
        ;; one-shot: close the field now, so the blur the re-render fires
        ;; cannot post a second rename while this one is in flight
        (swap! state assoc :editing nil :pending-focus new-elk :focus-center false)
        (rename-cached-layouts! old-elk new-elk (when box? [old-id to]))
        (when box? (rename-collapsed! old-id to))
        (let [ok? (try
                    (js-await (post-edit! (conj (vec (:ops with)) (editor/rename-op tgt to))))
                    (nil? (:edit-error @state))
                    (catch :default _ false))]
          (when-not ok?
            (rename-cached-layouts! new-elk old-elk (when box? [to old-id]))
            (when box? (rename-collapsed! to old-id))
            (swap! state assoc :pending-focus nil)
            ;; reopen with the rejected text so it can be corrected
            (when (= old-elk (:elk-id (:selected @state)))
              (cond
                (nil? with) (start-editing! ID-FIELD to)
                (some? (:field with)) (start-editing! (:field with) (:text with))))))))))

(defn- enter-select!
  "Select mode, with scene ids `ids` selected; with `rect?` the next drag
  spans a rectangle whose nodes and boxes join them."
  [ids rect?]
  (cancel-pick!)
  (swap! state assoc :multi {:ids ids :rect rect?} :selected nil :editing nil :id-entry nil :chord nil))

(defn- select-all!
  "s a: select mode with every node and box selected."
  []
  (let [sc (:scene @state)]
    (enter-select! (set (hit/selectable-ids sc (absent-status @state))) false)))

(defn- rect-drag
  "The canvas's drag hook after s r: the drag spans a rectangle, and
  letting go adds the nodes and boxes wholly inside it to the selection."
  [gx gy]
  (when (:rect (:multi @state))
    (let [r (atom {:x0 gx :y0 gy :x1 gx :y1 gy})]
      {:move (fn [dx dy]
               (swap! r assoc :x1 (+ gx dx) :y1 (+ gy dy))
               ;; Esc mid-drag cancelled it: no rectangle comes back
               (when (:rect (:multi @state)) (canvas/set-marquee! @r)))
       :end (fn []
              (canvas/set-marquee! nil)
              ;; Esc mid-drag cancelled it
              (when-let [m (:multi @state)]
                (when (:rect m)
                  (swap! state assoc :multi {:ids (into (:ids m) (hit/ids-in-rect (:scene @state) @r (absent-status @state))) :rect false}))))
       :cancel (fn [] (canvas/set-marquee! nil))})))

(defn- ^:async fetch-copy
  "What /api/copy answers for scene ids `ids`: {:edn the clipboard text
  :ids the targets it took}; throws its error."
  [ids]
  (let [out (js-await (.json (js-await (post-json "api/copy" (graph-request {:file (:edit-target @state)
                                                                               :ids (editor/selection-targets ids)})))))]
    (if (some? (:error out)) (throw (js/Error. (:error out))) out)))

(defn- write-clipboard!
  "Put the text that promise `text-p` resolves to on the clipboard. A
  ClipboardItem takes the promise itself, so the write still counts as
  the key press's when the text comes later (Safari insists)."
  [text-p]
  (if (some? (.-ClipboardItem js/window))
    (.write js/navigator.clipboard
            [(js/ClipboardItem. {"text/plain" (.then text-p (fn [t] (js/Blob. [t] {:type "text/plain"})))})])
    (.then text-p (fn [t] (.writeText js/navigator.clipboard t)))))

(defn- ^:async copy-selected!
  "y y (cut false) / x x (cut true): the selected nodes and boxes, what
  the boxes hold and the edges among them all onto the clipboard as EDN,
  for p p here or in another graph. A cut then deletes all of it in one
  edit. Select mode ends."
  [cut]
  (let [sel (vec (:ids (:multi @state)))
        out-p (fetch-copy sel)
        ok? (try (js-await (write-clipboard! (.then out-p (fn [o] (:edn o)))))
                 true
                 (catch :default e
                   ;; the server's own error, when it had one, says more
                   ;; than the clipboard's
                   (let [msg (try (js-await out-p) (.-message e) (catch :default e2 (.-message e2)))]
                     (swap! state assoc :notice (str (if cut "Cut" "Copy") " failed: " msg)))
                   false))]
    (when ok?
      (let [ids (:ids (js-await out-p))
            n (count ids)]
        (swap! state assoc :multi nil)
        (if cut
          (do (js-await (post-edit! [(editor/delete-selection-op sel)]))
              (when (nil? (:edit-error @state)) (flash! (str "cut " n " — p p pastes them"))))
          (flash! (str "copied " n " — p p pastes them, here or in another graph")))))))

(defn- ^:async delete-selected!
  "d d in select mode: delete the selected nodes and boxes with what the
  boxes hold — what x x would cut — in one edit. Select mode ends."
  []
  (let [sel (vec (:ids (:multi @state)))]
    (swap! state assoc :multi nil)
    (try (js-await (post-edit! [(editor/delete-selection-op sel)]))
         (catch :default e (swap! state assoc :edit-error (.-message e))))))

(defn- ^:async paste!
  "p p: the nodes and boxes on the clipboard into the graph — into the
  selected box, else at the top level. Ids already taken get -1, -2, …"
  [sel]
  (let [text (try (js-await (.readText js/navigator.clipboard))
                  (catch :default e
                    (swap! state assoc :notice (str "Paste failed: the clipboard can't be read (" (.-message e) ")"))
                    nil))]
    (when (some? text)
      (js-await (post-edit! [(editor/paste-op text sel)]))
      (when (nil? (:edit-error @state)) (flash! "pasted — Ctrl+Z takes it back")))))

(defn- ^:async delete! [tgt]
  (js-await (post-edit! [(editor/delete-op tgt)]))
  ;; :selected is a payload snapshot, not a live lookup — after a
  ;; successful delete the element it describes is gone from the
  ;; reloaded graph, so the panel would keep showing stale data.
  (when (nil? (:edit-error @state))
    (on-select nil)))

(defn- effective-theme
  "The theme to show for graph g: the file's :theme (resolved by the
  server), else your theme `pref`, else light or dark as the OS has it."
  [g pref os-theme]
  (or (:theme g) (get themes/THEMES pref) (get themes/THEMES os-theme)
      (get themes/THEMES :light)))

(defn- apply-theme!
  "Paint page and canvas in theme, a complete theme map: the chrome via
  CSS custom properties on <html>, the canvas via the painter's palette.
  Call it before the state change that re-renders — rendering is
  synchronous and the collapsed-panel dots read the palette."
  [theme]
  (let [style (.. js/document -documentElement -style)]
    (doseq [[k v] (theme-vars theme)]
      (.setProperty style k v)))
  (canvas/set-theme! theme)
  (canvas/request-paint!))

(defn- ^:async load-prefs!
  "Take your stored choices (/api/prefs) into state and paint the theme;
  the valid ones only, and none when the server can't say."
  []
  (let [p (try (js-await (.json (js-await (js/fetch "api/prefs"))))
               (catch :default _ {}))
        theme (some #(when (= (:theme p) %) %) themes/NAMES)]
    (apply-theme! (effective-theme (:graph @state) theme (:theme @state)))
    (swap! state assoc :theme-pref theme :vi-pref (= "on" (:vi p)))
    ;; a doc focused before the prefs came shows vi mode's block now
    (when-let [el (js/document.getElementById "md-text")]
      (when (identical? el (.-activeElement js/document))
        (vim-select! el (.-selectionStart el))))))

(defn- ^:async fetch-source
  "Raw EDN text from /api/source (which = \"old\"|\"new\"|nil), or nil on
  any failure — a failed fetch degrades the export to metadata-less."
  [which]
  (try
    (let [fq (file-query)
          resp (js-await (js/fetch (str "api/source" fq
                                        (when (some? which)
                                          (str (if (= fq "") "?" "&") "which=" which)))))
          text (js-await (.text resp))]
      (when (.-ok resp) text))
    (catch :default _ nil)))

(defn- ^:async export-sources
  "The [key text] pairs an export embeds: the served EDN, or in compare
  mode the old and new EDN — each omitted when its fetch fails."
  [g]
  (if (some? (:compare g))
    (let [o (js-await (fetch-source "old"))
          n (js-await (fetch-source "new"))]
      (cond-> []
        (some? o) (conj ["simpleviz-edn-old" o])
        (some? n) (conj ["simpleviz-edn-new" n])))
    (let [s (js-await (fetch-source nil))]
      (if (some? s) [["simpleviz-edn" s]] []))))

(defn- export-name
  "Download name for an export of g, without extension: the served
  file's name minus .edn/.png/.svg, else \"graph\"."
  [g]
  (let [f (:file g)]
    (if (some? f) (.replace f (js/RegExp. "\\.(edn|png|svg)$") "") "graph")))

(defn- download-blob!
  "Trigger a browser download of blob as <nm>.<ext> via a throwaway
  object URL and anchor click."
  [blob nm ext]
  (let [url (js/URL.createObjectURL blob)
        a (js/document.createElement "a")]
    (set! (.-href a) url)
    (set! (.-download a) (str nm "." ext))
    (.click a)
    (js/setTimeout (fn [] (js/URL.revokeObjectURL url)) 1000)))

(defn- ^:async png-bytes
  "The PNG ⇩ downloads, as a Uint8Array, the sources embedded (plain if
  embedding fails for some unexpected reason). Throws when the canvas
  cannot be encoded."
  []
  (let [pairs (js-await (export-sources (:graph @state)))
        cnv (canvas/export-canvas (:scene @state))
        blob (js-await (js/Promise. (fn [res] (.toBlob cnv res "image/png"))))]
    (when (nil? blob)
      (throw (js/Error. "PNG export failed — the diagram may be too large")))
    (let [u8 (js/Uint8Array. (js-await (.arrayBuffer blob)))]
      (try (png/embed-many u8 pairs)
           (catch :default _ u8)))))

(defn- ^:async svg-text
  "The SVG ⇩ downloads, the sources embedded (see svg/svg-document)."
  []
  (canvas/export-svg (:scene @state) (js-await (export-sources (:graph @state)))))

(defn- ^:async export-png!
  "Download the whole diagram as PNG; a failure shows in the error banner."
  []
  (when (some? (:scene @state))
    (let [nm (export-name (:graph @state))]
      (try (download-blob! (js/Blob. [(js-await (png-bytes))] {:type "image/png"}) nm "png")
           (catch :default e (swap! state assoc :notice (.-message e)))))))

(defn- ^:async export-svg!
  "Download the whole diagram as SVG, the source EDN embedded like the
  PNG's. A failure shows in the error banner, as the PNG export's does,
  rather than as an unseen rejected promise."
  []
  (when (some? (:scene @state))
    (let [nm (export-name (:graph @state))]
      (try (download-blob! (js/Blob. [(js-await (svg-text))] {:type "image/svg+xml"}) nm "svg")
           (catch :default e
             (swap! state assoc :notice
                    (str "SVG export failed — " (or (.-message e) (str e)))))))))

(defn- sleep [ms] (js/Promise. (fn [res] (js/setTimeout res ms))))

(defn- ^:async settled
  "(readiness @state) once it isn't nil. Polls every 50 ms — the CLI
  bounds the wait."
  [readiness]
  (let [r (readiness @state)]
    (if (some? r) r (do (js-await (sleep 50)) (js-await (settled readiness))))))

(defn- ^:async wait-for!
  "Resolve once (readiness @state) is {:ready true}; reject with its
  :error."
  [readiness]
  (let [r (js-await (settled readiness))]
    (if (some? (:error r)) (throw (js/Error. (:error r))) true)))

(defn- step-picture
  "The step of the graph shown as a page of the PDF draws it: the SVG of
  its scene (a blob URL), its size and the step's name."
  []
  (let [{:keys [scene] :as st} @state]
    {:width (:width scene) :height (:height scene) :label (step-label st (:step st))
     :svg (js/URL.createObjectURL (js/Blob. [(canvas/export-svg scene [])] {:type "image/svg+xml"}))}))

(defn- ^:async step-pictures
  "step-picture of each step of the graph shown from k on, onto `out`:
  each shown in turn and laid out first."
  [k out]
  (if (>= k (count (or (:states @state) [])))
    out
    (do (when (pos? k)
          (js-await (show-step! k))
          (js-await (settled editor/side-readiness)))
        (js-await (step-pictures (inc k) (conj out (step-picture)))))))

(defn- ^:async graph-side
  "The graph beside the slide presented, once laid out, as the PDF shows
  it: step-picture of each of its steps — the file as written the
  first — and its own :theme when it has one; or its error."
  []
  (let [r (js-await (settled editor/side-readiness))]
    (if (some? (:error r))
      {:kind "error" :text (:error r)}
      ;; a slide's ?step= names the one view it shows: a page of it alone
      {:kind "graph" :path (:side @state) :theme (:theme (:graph @state)) :problem (:step-error @state)
       :states (if (some? (:step (:present @state))) [(step-picture)] (js-await (step-pictures 0 [])))})))

(defn- ^:async print-sides
  "What the deck's slides from i on show beside them, onto `out`: each
  >> (and its compare) taken once, `taken` by \"dest compare\", by
  presenting the first slide that names it — an md file, a picture or
  why it can't show as presenting has it, a graph as graph-side."
  [i out taken]
  (let [ds (deck @state)
        s (nth ds i nil)
        k (when (some? (:side s)) (str (:side s) " " (slide-compare s) " " (slide-step s)))]
    (cond (nil? s) out
          (nil? k) (js-await (print-sides (inc i) (conj out nil) taken))
          (contains? taken k) (js-await (print-sides (inc i) (conj out (get taken k)) taken))
          :else (do (js-await (show-slide! i))
                    (let [side (or (:side (:present @state)) (js-await (graph-side)))]
                      (js-await (print-sides (inc i) (conj out side) (assoc taken k side))))))))

(defn- first-frame
  "Take the controls off `<video>` element v, on paper there is nothing
  to press; a promise that resolves once it has a frame to print, can't
  have one, or 5 s went by."
  [v]
  (set! (.-controls v) false)
  (js/Promise. (fn [ok]
                 (if (or (>= (.-readyState v) 2) (some? (.-error v)))
                   (ok nil)
                   (do (.addEventListener v "loadeddata" ok {:once true})
                       (.addEventListener v "error" ok {:once true})
                       (js/setTimeout ok 5000)
                       ;; metadata alone has no frame
                       (set! (.-preload v) "auto"))))))

(defn- ^:async pdf-export
  "window.simplevizExport for \"pdf\": wait for the md page, present each
  slide once to take what its >> shows, then lay the deck out a page
  per slide (print-view) and wait for what the pages still load —
  formula results and charts, pictures, the first frame of videos,
  fonts. {:slides n :pages m
  :problems [[slide-number why]]}, a page more for each step of a graph
  beside a slide, a problem each side that can't show:
  browser.clj prints the PDF of the page. A deck without slides fails."
  [theme]
  (js-await (wait-for! editor/deck-readiness))
  (when (empty? (deck @state))
    (throw (js/Error. (str (:path (:md @state)) " has no slides"))))
  (when (some? theme) (swap! state assoc :theme-pref theme))
  (let [sides (js-await (print-sides 0 [] {}))]
    (leave-present!)
    (apply-theme! (effective-theme nil (:theme-pref @state) (:theme @state)))
    (swap! state assoc :print sides)
    (js-await (settled (fn [_] (when (zero? @calc-in-flight) {:ready true}))))
    (js-await (.-ready js/document.fonts))
    (js-await (js/Promise.all (mapv (fn [img] (.catch (.decode img) (fn [_] nil)))
                                    (js/Array.from (js/document.querySelectorAll "#print img")))))
    (js-await (js/Promise.all (mapv first-frame (js/Array.from (js/document.querySelectorAll "#print video")))))
    {:slides (count sides)
     :pages (count (editor/print-pages sides))
     :problems (vec (keep-indexed (fn [i side] (cond (= "error" (:kind side)) [(inc i) (:text side)]
                                                     (some? (:problem side)) [(inc i) (:problem side)]))
                                  sides))}))

(defn- ^:async graph-export
  "window.simplevizExport for a graph: wait for it, take `theme` as this
  page's theme preference (never stored), expand every box, wait for the
  layout, then hand back what the ⇩ menu would download — {:data base64}
  for \"png\", {:data svg-text} for \"svg\"."
  [fmt theme]
  (js-await (wait-for! editor/load-readiness))
  (when (some? theme)
    (apply-theme! (effective-theme (:graph @state) theme (:theme @state)))
    (swap! state assoc :theme-pref theme))
  ;; a render error notice from before must not fail this export
  (swap! state assoc :notice nil)
  (when (pos? (.-size (:collapsed-boxes @state)))
    (swap! state assoc :collapsed-boxes #{} :selected nil)
    (js-await (relayout!)))
  (js-await (wait-for! editor/export-readiness))
  (if (= fmt "svg")
    {:data (js-await (svg-text))}
    {:data (png/bytes->base64 (js-await (png-bytes)))}))

(defn- headless-export
  "window.simplevizExport (simpleviz export, server/browser.clj): a
  graph's png or svg, or the pdf of an md page's slides."
  [opts]
  (if (= (.-format opts) "pdf")
    (pdf-export (.-theme opts))
    (graph-export (.-format opts) (.-theme opts))))

;; init
(defn- typing?
  "True while a text field or a menu has the focus — keys belong to it
  then (a focused menu jumps between options as letters are typed)."
  []
  (let [tag (.-tagName (.-activeElement js/document))]
    (or (= tag "INPUT") (= tag "TEXTAREA") (= tag "SELECT"))))

(defn- run-chord-action!
  "Do what the toolbar button for `action` would do for selection sel."
  [sel action]
  (start-action! sel (when (some? sel) (editor/target sel)) action))

(defn- handle-chord-key!
  "Feed a plain key press into the chords: it extends the pending keys
  (:chord) while they are the start of a longer chord for the
  selection; a complete chord runs and closes; any other key closes.
  Bare modifier, arrow and other named keys are not chord keys."
  [e]
  (let [k (.-key e)
        st @state
        sel (:selected st)
        pairs (working-pairs sel)
        path (conj (or (:chord st) []) k)]
    (when (and (= 1 (.-length k)) (nil? (:pick st)) (some? (:scene st)))
      (cond
        (editor/chord-prefix? (chord-kind st) path (avail-fn sel) pairs)
        (do (.preventDefault e) (swap! state assoc :chord path))

        (some? (:chord st))
        (do (.preventDefault e)
            (swap! state assoc :chord nil)
            (when-let [action (editor/chord-action (chord-kind st) path pairs)]
              (run-chord-action! sel action)))))))

(js/window.addEventListener "keydown"
  (fn [e]
    (cond
      ;; a video over the page has the keys
      (some? (:player @state)) (when (= (.-key e) "Escape") (close-player!))
      (some? (:sketch @state)) (sketchpad/key! e)

      (and (or (.-ctrlKey e) (.-metaKey e))
           (= (.toLowerCase (.-key e)) "s")
           (some? (:md @state)))
      (do (.preventDefault e) (save-md!))

      (and (presenting? @state) (not (typing?))
           (not (or (.-ctrlKey e) (.-metaKey e) (.-altKey e))))
      (present-key! e)

      (= (.-key e) "Escape") (do (cancel-pick!)
                                 (canvas/set-marquee! nil)
                                 (swap! state (fn [st]
                                                (let [m (:multi st)]
                                                  (assoc st :help false :chord nil :export-menu false :link-menu nil
                                                         :arrange false
                                                         ;; select mode ends, unless a chord or a rectangle was what Esc cancelled
                                                         :multi (cond (some? (:chord st)) m
                                                                      (:rect m) (assoc m :rect false)
                                                                      :else nil)))))
                                 (when (:full (:md @state))
                                   (swap! state assoc-in [:md :full] false)))
      ;; a held key must not complete its own chord
      (.-repeat e) nil
      (and (= (.-key e) "?") (not (typing?)))
      (do (.preventDefault e) (toggle-help!))
      (and (or (.-ctrlKey e) (.-metaKey e))
           (= (.toLowerCase (.-key e)) "z")
           (not (typing?))
           (current-edit-target-editable? @state))
      (do (.preventDefault e)
          (swap! state assoc :chord nil)
          (post-edit! [{:op "undo"}]))

      (and (not (or (.-ctrlKey e) (.-metaKey e) (.-altKey e)))
           (not (typing?))
           (current-edit-target-editable? @state))
      (handle-chord-key! e))))
;; a press anywhere outside the export menu closes it — ⇩ itself toggles
;; it — one outside the toolbar closes the pop-out, and one outside the
;; doc's link menu and its » markers closes that menu (capture phase, so
;; nothing that stops propagation keeps any of them open)
(js/document.addEventListener "pointerdown"
  (fn [e]
    (when (and (:export-menu @state)
               (not (.closest (.-target e) "#export-menu, #export-btn")))
      (swap! state assoc :export-menu false))
    (when (and (some? (:chord @state))
               (not (.closest (.-target e) "#selection-toolbar")))
      (swap! state assoc :chord nil))
    (when (and (some? (:link-menu @state))
               (not (.closest (.-target e) ".md-link-menu, .md-mark")))
      (swap! state assoc :link-menu nil)))
  true)
(canvas/set-repaint! paint-now!)
;; the headless export's entry point (simpleviz export, server/browser.clj)
(set! (.-simplevizExport js/window) headless-export)
(apply-theme! (effective-theme (:graph @state) (:theme-pref @state) (:theme @state)))
(add-watch state :render (fn [_ _ _ _] (rerender!)))
(canvas/setup-pan-zoom! (js/document.getElementById "canvas-wrap"))
(canvas/set-drag-hook! (fn [gx gy] (or (rect-drag gx gy) (arrange-drag gx gy))))
;; the grid's dots show while arranging, and rings on the edge ends
;; that can be dragged
(add-watch state :arrange-grid
  (fn [_ _ old new]
    (let [on (arranging? new)]
      (when (not= (arranging? old) on)
        (canvas/set-grid! (when on manual/GRID)))
      (when (or (not= (arranging? old) on) (and on (not (identical? (:placed old) (:placed new)))))
        (canvas/set-handles! (when on (manual/end-points (:placed new))))))))
(sketchpad/init! {:state state :post! post-edit! :file-url file-url})
;; the sketch open follows the file
(add-watch state :sketch (fn [_ _ old new] (when-not (identical? (:graph old) (:graph new)) (sketchpad/adopt!))))
(rerender!)
;; your theme must be in before the first graph paints
;; the server hears what to watch once the page knows what it shows:
;; the first answer runs tick, which would load-nav! again before then
(.then (load-prefs!) (fn [_] (.finally (load-nav!) connect-watch!)))
(add-watch state :watch (fn [_ _ _ _] (send-watch!)))
;; poll-md! skips a doc change pushed while a save runs: look once more
;; when the save is through
(add-watch state :md-saved
  (fn [_ _ old new]
    (when (and (:saving (:md old)) (not (:saving (:md new))))
      (poll-md!))))
(js/window.addEventListener "resize" (fn [_] (queue-measure!) (sync-split!)))
(.then (.-ready js/document.fonts) (fn [_] (queue-measure!)))
;; unsaved doc edits: the browser asks before the tab closes or reloads
(js/window.addEventListener "beforeunload"
  (fn [e]
    (when (editor/md-dirty? (:md @state))
      (.preventDefault e)
      (set! (.-returnValue e) ""))))
