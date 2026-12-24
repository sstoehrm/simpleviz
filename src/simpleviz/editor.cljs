(ns simpleviz.editor
  (:require [mdlinks :as mdlinks]
            [paths :refer [md-path? resolve-ref video-path?]]))

;; Pure op-payload builders — the DOM-facing code in app.cljs stays thin.

(defn elk-target
  "The op target of top-level elk id `id` (\"n:a\", \"b:grp\")."
  [id]
  {:section (if (.startsWith id "n:") "nodes" "boxes") :id (.slice id 2)})

(defn target
  "The op target for a selection. An edge is keyed by its pair as written
  in the file (carried in attrs :nodes): a :<- edge is displayed with
  source and target swapped, so the displayed pair would miss the key."
  [sel]
  (case (:kind sel)
    "edge" {:section "edges" :id (or (:nodes (:attrs sel)) [(:source sel) (:target sel)])}
    ("node" "box") (elk-target (:elk-id sel))))

(defn retarget-end
  "Which end of the file key the displayed `end` (\"source\"/\"target\")
  of the selected edge is: the two are swapped for a :<- edge."
  [sel end]
  (if (= "<-" (:direction (:attrs sel)))
    (if (= end "source") "target" "source")
    end))

(defn set-attr-op [tgt attr value-text scalar?]
  (assoc tgt :op "set-attr" :attr attr :value value-text :fallback scalar?))

(defn del-attr-op [tgt attr]
  (assoc tgt :op "del-attr" :attr attr))

(defn delete-op [tgt]
  (assoc tgt :op "delete"))

(defn rename-op
  "Give the selected node or box the id `to` (whitespace-trimmed); the
  server rewrites every reference along with the key."
  [tgt to]
  (assoc tgt :op "rename" :to (.trim to)))

(defn name->id
  "The id a display name suggests: lowercased, every run of characters
  the server would not accept in a keyword id (its ident alphabet is
  letters, digits and *+!_'?<>=./-) collapsed to one dash — as is any
  run of dashes that results — and no dash at either end. Empty when
  nothing legal is left."
  [nm]
  (-> (.toLowerCase (str nm))
      (.replace (js/RegExp. "[^a-z0-9*+!_'?<>=./-]+" "g") "-")
      (.replace (js/RegExp. "-{2,}" "g") "-")
      (.replace (js/RegExp. "^-+|-+$" "g") "")))

(defn derived-id
  "The id a name edit on `tgt` should rename the element to, or nil
  when no rename should ride along: the target is an edge (no id of
  its own), the name yields no legal id, or it already is the id."
  [tgt name-text]
  (when (not= "edges" (:section tgt))
    (let [id (name->id name-text)]
      (when (and (not= id "") (not= id (:id tgt)))
        id))))

(defn direction-op [tgt dir]
  {:op "set-direction" :edge (:id tgt) :direction dir})

(defn- bare-id [item] (.slice (:id item) 2))

(defn- text-attr-op
  "The set-attr op giving the new element `id` of `section` the text
  attribute `attr`. The value goes as an EDN string literal (no scalar
  fallback), so \"2024\" or \"nil\" stay text."
  [section id attr value]
  (set-attr-op {:section section :id id} attr (pr-str value) false))

(defn- name-op [section id nm] (text-attr-op section id "name" nm))

(defn parse-entry
  "The creation prompt's text split at the first `::` into the name and
  the type, both trimmed: {:name .. :type ..}, :type nil when there is
  none (or it is empty)."
  [text]
  (let [text (str text)
        i (.indexOf text "::")
        [nm tp] (if (neg? i) [text ""] [(.slice text 0 i) (.slice text (+ i 2))])
        tp (.trim tp)]
    {:name (.trim nm) :type (if (= tp "") nil tp)}))

(defn add-node-ops
  "Ops to create a new free-standing node (no selection required) named
  `nm`; the caller derives `new-id` from the name (name->id)."
  [new-id nm]
  [{:op "add-node" :id new-id}
   (name-op "nodes" new-id nm)])

(defn add-connected-ops
  "Ops to create a new node named `nm` and wire an edge from the
  selected node to it."
  [from new-id nm]
  [{:op "add-node" :id new-id}
   (name-op "nodes" new-id nm)
   {:op "add-edge" :from from :to new-id :direction "->"}])

(defn add-node-in-box-ops
  "Ops to create a new node named `nm` as a member of box `box-id`."
  [box-id new-id nm]
  [{:op "add-node" :id new-id}
   (name-op "nodes" new-id nm)
   {:op "box-add" :box box-id :member new-id}])

(defn named-edge-ops
  "The add-edge ops of a connect pick with a set-attr naming the new
  edge `nm` appended; unchanged when the name is blank."
  [ops nm]
  (let [nm (.trim (str nm))
        {:keys [from to]} (first ops)]
    (if (= nm "")
      ops
      (conj (vec ops) (name-op "edges" [from to] nm)))))

(defn box-remove-op
  "Ops to take `member-id` out of box `box-id` (the server moves it to
  the enclosing box, if any)."
  [box-id member-id]
  [{:op "box-remove" :box box-id :member member-id}])

(defn- with-type
  "ops with a set-attr :type appended for element `id` of `section`
  when the prompt named a type."
  [ops section id tp]
  (if (nil? tp) ops (conj (vec ops) (text-attr-op section id "type" tp))))

(defn- into-box
  "ops with the new element `id` put into box `box` appended — nothing
  at top level (box nil), where a box-add would fail the batch."
  [ops box id]
  (if (some? box) (conj (vec ops) {:op "box-add" :box box :member id}) ops))

(defn- add-box-ops [id nm]
  [{:op "add-box" :id id} (name-op "boxes" id nm)])

(defn- split-ops
  "Ops putting new node `id` between the ends of edge [a b] (file
  order): the edge keeps its attrs and becomes [a id]; [id b] gets
  only the direction."
  [[a b] id nm parent direction]
  (-> (add-node-ops id nm)
      (into-box parent id)
      (conj {:op "retarget-edge" :edge [a b] :end "target" :to id})
      (conj (cond-> {:op "add-edge" :from id :to b}
              (some? direction) (assoc :direction direction)))))

(defn creation-ops
  "What the toolbar's creation prompt `entry` ({:for kind :text text},
  an edge prompt also carrying the pick's :ops) submits for the
  selection target tgt: {:ops [...] :focus scene-id} — :focus the new
  element to select once it lands (nil for an edge). The text is
  `name` or `name::type` (parse-entry); the id is derived from the
  name (name->id); nil when the name yields none, so the prompt stays
  open. An edge is created unnamed on an empty name. `:parent` (a box
  name or nil) places sibling/connect-here/incoming/split; a split
  also carries the edge's `:direction`."
  [entry tgt]
  (let [{nm :name tp :type} (parse-entry (:text entry))
        id (name->id nm)
        from (:id tgt)]
    (if (= (:for entry) "edge")
      (let [ops (:ops entry)
            {:keys [from to]} (first ops)]
        {:ops (with-type (named-edge-ops ops nm) "edges" [from to] tp) :focus nil})
      (when (not= id "")
        (if-let [[ops section]
                 (case (:for entry)
                   "connect" [(add-connected-ops from id nm) "nodes"]
                   "newbox" [(wrap-in-box-ops from id nm) "boxes"]
                   "inbox" [(add-node-in-box-ops from id nm) "nodes"]
                   "node" [(add-node-ops id nm) "nodes"]
                   "box" [(add-box-ops id nm) "boxes"]
                   "box-inbox" [(into-box (add-box-ops id nm) from id) "boxes"]
                   "sibling" [(into-box (add-node-ops id nm) (:parent entry) id) "nodes"]
                   "connect-here" [(into-box (add-connected-ops from id nm) (:parent entry) id) "nodes"]
                   "incoming" [(into-box (conj (vec (add-node-ops id nm))
                                               {:op "add-edge" :from id :to from :direction "->"})
                                         (:parent entry) id)
                               "nodes"]
                   "split" [(split-ops from id nm (:parent entry) (:direction entry)) "nodes"]
                   nil)]
          {:ops (with-type ops section id tp) :focus (str (if (= section "boxes") "b:" "n:") id)}
          nil)))))

(defn wrap-in-box-ops
  "Ops to create a new box named `nm` around the selected node or box;
  the server also moves the member out of its old parent box into the
  new one."
  [member-id box-id nm]
  [{:op "wrap" :box box-id :member member-id}
   (name-op "boxes" box-id nm)])

(defn edit-body
  "The /api/edit POST body: routes ops to whichever file (\"old\"/\"new\")
  is the current edit target."
  [file ops]
  {:file file :ops ops})

(defn theme-menu
  "The theme menu's state. It is yours: `pref`, the built-in you picked
  (kept on the server; nil or \"\" follows the OS), for every graph
  without :theme. A :theme in graph g's file wins (#115): the menu then
  shows the file's theme (\"custom\" for a :theme map), marked :file,
  and is disabled — change it in the file."
  [g pref]
  (let [file? (some? (:theme g))]
    (if file?
      {:value (or (:theme-name g) "custom") :file true :disabled true
       :title "This graph sets its own theme (:theme in the file); edit the file to change it"}
      {:value (or pref "") :file false :disabled false
       :title "Your theme, for every graph without :theme"})))

(defn create-body
  "The /api/create POST body: the served-folder path a followed ref
  names and the file (\"old\"/\"new\") being edited, which is the side
  a comparison creates — under `compare` when the followed graph has one."
  [file path & [compare]]
  (cond-> {:file file :path path}
    (some? compare) (assoc :compare compare)))

(defn pick-ops
  "Ops for a pick-mode hit, or nil when item isn't a valid target for
  pick (keep picking). pick is one of:
  {:mode \"retarget\" :edge [a b] :end \"source\"|\"target\"} — any node
  or box is a valid new endpoint;
  {:mode \"into-box\" :member id} — only a box is valid, not the member itself;
  {:mode \"box-take\" :box id :want \"node\"|\"box\"} — only an item of
  the wanted kind is valid, and not the box itself;
  {:mode \"box-drop\" :box id} — only a node whose :parent is that box."
  [pick item]
  (let [kind (:kind item)]
    (case (:mode pick)
      "retarget" (if (or (= kind "node") (= kind "box"))
                   [{:op "retarget-edge" :edge (:edge pick)
                     :end (:end pick) :to (bare-id item)}]
                   nil)
      "into-box" (if (and (= kind "box") (not= (bare-id item) (:member pick)))
                   [{:op "box-add" :box (bare-id item) :member (:member pick)}]
                   nil)
      "connect" (if (and (or (= kind "node") (= kind "box"))
                         (not= (bare-id item) (:from pick)))
                  [{:op "add-edge" :from (:from pick) :to (bare-id item)
                    :direction "->"}]
                  nil)
      "box-take" (if (and (= kind (:want pick))
                          (not= (bare-id item) (:box pick)))
                   [{:op "box-add" :box (:box pick) :member (bare-id item)}]
                   nil)
      "box-drop" (if (and (= kind "node") (= (:parent item) (:box pick)))
                   [{:op "box-remove" :box (:box pick) :member (bare-id item)}]
                   nil)
      nil)))

(defn blur-text
  "The text to commit on a blur event for field k, or nil when the blur
  is a side effect of :editing having already moved on — Escape cleared
  it, or a successful Enter save already cleared it — rather than the
  user actually clicking/tabbing away with the field still open.
  Removing the focused textarea from the DOM (which the re-render after
  either of those does) fires a native blur synchronously; without this
  guard that stale blur would re-post with nil/stale text and clobber
  the value that was just saved (or restored) a moment earlier."
  [editing k]
  (when (= k (:attr editing))
    (:text editing)))

(defn scalar?
  "True when v is not a collection (vector or map) — squint sets arrive
  post-JSON as vectors, so those two predicates cover everything
  non-scalar the inspector can show."
  [v]
  (not (or (vector? v) (map? v))))

(defn edn-text
  "Recursive EDN printer for squint data (plain JS values post-JSON):
  strings quoted/escaped via pr-str, keys of maps rendered with a
  leading `:` (attrs maps are conventionally keyword-keyed), numbers
  and booleans as-is, vectors/maps bracketed and recursed into."
  [v]
  (cond
    (nil? v) "nil"
    (string? v) (pr-str v)
    (vector? v) (str "[" (.join (mapv edn-text v) " ") "]")
    (map? v) (str "{" (.join (mapv (fn [[k x]] (str ":" k " " (edn-text x)))
                                   (js/Object.entries v))
                             " ")
                  "}")
    :else (str v)))

(defn value->edn-text
  "Seed text for the inspector's edit field: a string value edits as its
  own raw text (no surrounding quotes to fight with); anything else
  seeds from its EDN printed form."
  [v]
  (if (string? v) v (edn-text v)))

;; ---- refs between graphs ----

(defn top-box-of
  "The outermost box around scene id `scene-id` (\"n:api\", \"b:grp\"):
  walks `parent-of` (scene id -> box name) up to the last box; nil when
  the id is in no box."
  [parent-of scene-id]
  (loop [box (get parent-of scene-id)]
    (when (some? box)
      (let [up (get parent-of (str "b:" box))]
        (if (some? up) (recur up) box)))))

(defn find-element
  "The scene id of what `el` names in graph payload g: a node, else a box,
  of that id, else the edge between two ends (\"web,api\", in either
  order); nil when there is none."
  [g el]
  (let [box? (fn [nm] (some (fn [b] (= nm (:name b))) (:boxes g)))
        joins? (fn [e [a b]] (or (and (= a (:source e)) (= b (:target e)))
                                 (and (= b (:source e)) (= a (:target e)))))]
    (cond
      (js/Object.hasOwn (or (:nodes g) {}) el) (str "n:" el)
      (box? el) (str "b:" el)
      :else (let [ends (mdlinks/element-ends el)
                  e (some (fn [e] (when (some (fn [p] (joins? e p)) ends) e)) (:edges g))]
              (when (some? e) (:id e))))))

(defn boxes-around
  "The set of boxes that must be open for scene id `id` of graph payload g
  to be drawn: those around the node or box, or around an edge's two
  ends."
  [g id]
  (let [e (some (fn [e] (when (= id (:id e)) e)) (:edges g))
        up (fn [id] (loop [box (get (:parent-of g) id) acc []]
                      (if (some? box)
                        (recur (get (:parent-of g) (str "b:" box)) (conj acc box))
                        acc)))]
    (set (if (some? e)
           (concat (up (:source-id e)) (up (:target-id e)))
           (up id)))))

(defn parent-box
  "The box directly containing element `id` — the node of that name,
  else the box — nil at top level. `parent-of` maps scene ids to box
  names."
  [parent-of id]
  (or (get parent-of (str "n:" id)) (get parent-of (str "b:" id)) nil))

(defn split-parent
  "Where a node splitting edge [a b] goes: the ends' box when both sit
  directly in the same one, else top level (nil)."
  [parent-of [a b]]
  (let [pa (parent-box parent-of a)]
    (when (= pa (parent-box parent-of b)) pa)))

(defn- trail-at
  "A trail entry: the root-relative `path` visited, with the compare it
  was shown under when there was one."
  [path compare]
  (if (and (some? compare) (not= compare "")) {:path path :compare compare} {:path path}))

(defn- trail-entry
  "The trail entry one item of the URL's trail names: the path
  URL-encoded, then `:` and the compare suffix when that graph was
  compared (an encoded path holds no raw `:`); an empty one is none."
  [e]
  (let [k (.indexOf e ":")]
    (trail-at (js/decodeURIComponent (if (neg? k) e (.slice e 0 k)))
              (when-not (neg? k) (js/decodeURIComponent (.slice e (inc k)))))))

(defn parse-nav
  "The page's navigation state from its query string: {:file
  root-relative path or nil (the root file) :trail [entries visited
  before it, trail-at]}, plus :focus (a scene id, \"n:api\", or
  as a link names it, \"#api\") when the URL names an element to select, :side (root-relative) when an md page
  shows a graph beside it, :slide (1-based) while it is presented, and
  :compare (a fork suffix) when the graph shown — the file, or the side
  graph — is compared. Each trail entry is URL-encoded on its own
  inside the parameter, so commas in file names survive."
  [query-string]
  (let [p (js/URLSearchParams. (str (if (nil? query-string) "" query-string)))
        file (.get p "file")
        trail (.get p "trail")
        focus (.get p "focus")
        side (.get p "side")
        compare (.get p "compare")
        slide (js/Number (.get p "slide"))
        entries (if (or (nil? trail) (= trail "")) [] (mapv trail-entry (.split trail ",")))]
    (cond-> {:file (if (or (nil? file) (= file "")) nil file)
             :trail entries}
      (and (some? focus) (not= focus "")) (assoc :focus focus)
      (and (some? side) (not= side "")) (assoc :side side)
      (and (some? compare) (not= compare "")) (assoc :compare compare)
      (and (js/Number.isInteger slide) (pos? slide)) (assoc :slide slide))))

(defn- with-param
  "Query string `query` with parameter k set to v, or dropped when v is
  nil; its other parameters stay."
  [query k v]
  (let [p (js/URLSearchParams. (str (if (nil? query) "" query)))]
    (if (some? v) (.set p k (str v)) (.delete p k))
    (let [s (.toString p)]
      (if (= s "") "" (str "?" s)))))

(defn with-side
  "Query string `query` with the side graph set to `side`, or dropped
  when nil; its other parameters stay."
  [query side]
  (with-param query "side" side))

(defn with-compare
  "Query string `query` with the graph shown compared under suffix `c`,
  or not compared when nil; its other parameters stay."
  [query c]
  (with-param query "compare" c))

(defn with-slide
  "Query string `query` with the presented slide (1-based) set to `n`,
  or dropped when nil; its other parameters stay."
  [query n]
  (with-param query "slide" n))

(defn nav-query
  "The query string (\"\" or \"?file=..&trail=..&focus=..&compare=..\")
  for showing `file` (nil = root) with `trail` behind it and,
  optionally, element `focus` selected and the graph compared under
  `compare` — the inverse of parse-nav."
  [file trail & [focus compare]]
  (let [p (js/URLSearchParams.)]
    (when (some? file) (.set p "file" file))
    (when (seq trail)
      (.set p "trail" (.join (into-array
                              (map (fn [{:keys [path compare]}]
                                     (str (js/encodeURIComponent path)
                                          (when (some? compare) (str ":" (js/encodeURIComponent compare)))))
                                   trail))
                             ",")))
    (when (some? focus) (.set p "focus" focus))
    (when (some? compare) (.set p "compare" compare))
    (let [s (.toString p)]
      (if (= s "") "" (str "?" s)))))

(defn follow-url
  "Query string for following a ref or pair from `current-path` to
  `target`: the current file joins the end of the trail; `focus`, when
  given, is the element to select there. `from` is the current file's
  compare, `to` the target's."
  [current-path trail target & [focus {:keys [from to]}]]
  (nav-query target (conj (vec trail) (trail-at current-path from)) focus to))

(defn follow-compare
  "The compare to show `target` under when it is followed: none for an
  md file; else the link's own (`own`, an md link's ?compare=), else
  the one the graph followed from has (`inherited`, for a ref or pair)."
  [target own inherited]
  (cond (md-path? target) nil
        (some? own) own
        (some? inherited) inherited
        :else nil))

(defn crumb-url
  "Query string for going back to trail entry i: it becomes the file
  shown, the entries before it stay the trail. Back to an md page, the
  graph followed from it (the next entry, or `current` after the last)
  shows beside it again: from an md page a graph opens beside it, so
  one after it was put in full view from there. Each entry keeps its
  compare, `current` the one `compare` names."
  [trail i & [current {:keys [compare]}]]
  (let [{f :path} (nth trail i)
        nxt (if (>= (inc i) (count trail)) (trail-at current compare) (nth trail (inc i)))
        q (nav-query f (subvec (vec trail) 0 i) nil (:compare (nth trail i)))]
    (if (and (md-path? f) (some? (:path nxt)) (not (md-path? (:path nxt))))
      (with-compare (with-side q (:path nxt)) (:compare nxt))
      q)))

(defn banner-visible?
  "Show a banner with `text` unless it's empty or the viewer dismissed
  exactly this text (`dismissed`, nil when nothing was): a dismissed
  warnings or error banner comes back once its content changes."
  [text dismissed]
  (boolean (and (some? text) (not= text "") (not= text dismissed))))

(defn ref-of
  "The selection's :ref (or attr k, e.g. :md-ref) when it is a non-blank
  string, else nil."
  ([sel] (ref-of sel :ref))
  ([sel k]
   (let [r (get (:attrs sel) k)]
     (when (and (string? r) (not= (.trim r) "")) r))))

;; ---- docs (:md-ref) ----

(defn md-target
  "Where the selection's :md-ref points, for the doc editor: nil without
  a non-blank string one, {:path root-relative} for an .md file under
  the root (resolved against `current-path`, the graph file shown), else
  {:error msg} for the banner."
  [current-path sel]
  (when-let [r (ref-of sel :md-ref)]
    (let [p (resolve-ref current-path r)]
      (cond
        (nil? p) {:error (str ":md-ref " (pr-str r) " leaves the served folder")}
        (not (md-path? p)) {:error (str ":md-ref " (pr-str r) " is not an .md file")}
        :else {:path p}))))

(defn doc-kind
  "What the page shows for root-relative `path`: \"md\" for an .md file
  (any case), \"video\" for one it plays, else \"graph\"."
  [path]
  (cond (md-path? path) "md" (video-path? path) "video" :else "graph"))

(defn link-target
  "Where following markdown link destination `dest` in the md file at
  `md-path` leads: {:path root-relative :kind \"md\"|\"graph\"|\"video\"}, or
  {:error msg} when it climbs above the served folder."
  [md-path dest]
  (let [p (resolve-ref md-path dest)]
    (if (nil? p)
      {:error (str "link " (pr-str dest) " leaves the served folder")}
      {:path p :kind (doc-kind p)})))

(defn line-markers
  "The » gutter's markers for `links` (mdlinks/links of the doc text):
  one per line holding followable links, in line order."
  [links]
  (reduce (fn [acc l]
            (let [n (count acc)]
              (if (and (pos? n) (= (:line (nth acc (dec n))) (:line l)))
                (assoc acc (dec n) (update (nth acc (dec n)) :links conj l))
                (conj acc {:line (:line l) :links [l]}))))
          []
          (filterv (fn [l] (mdlinks/followable? (:dest l))) links)))

(defn- step-number
  "The number of step `token` of a graph whose steps (from 1) are named
  `names`: a number is the step's own, even when a step is named like
  one; \"start\" is 0, the file as written; any other the first step of
  that name. A string why when there is none."
  [names token]
  (let [n (count names)]
    (cond (.test (js/RegExp. "^[0-9]+$") token)
          (let [k (js/Number token)] (if (<= k n) k (str "no step " k ", the last is " n)))
          (= token "start") 0
          :else (let [i (.indexOf names token)]
                  (if (neg? i) (str "no step named " (pr-str token)) (inc i))))))

(defn step-view
  "What a link's ?step= `step` shows of a graph whose steps are named
  `names`: {:step k :compare c}, step k (0: the file as written)
  compared with step c (old → k), c nil when not compared — \"2\", a
  name, or \"start\" shows that step, \"1..3\" compares step 1 with 3.
  No step shows the file as written. {:error why} when it can't, also
  next to fork compare `compare`: a fork comparison has no steps."
  [names step compare]
  (if (nil? step)
    {:step 0 :compare nil}
    (let [why (fn [msg] {:error (str "?step=" step " — " msg)})
          dots (.indexOf step "..")
          tokens (if (neg? dots) [(.trim step)] [(.trim (subs step 0 dots)) (.trim (subs step (+ dots 2)))])
          ks (mapv (fn [t] (step-number names t)) tokens)
          bad (first (filter string? ks))]
      (cond (some? compare) (why "not with ?compare=, a comparison with a fork has no steps")
            (empty? names) (why "the graph has no steps")
            (some? bad) (why bad)
            (= 1 (count ks)) {:step (first ks) :compare nil}
            (= (first ks) (second ks)) (why "compares a step with itself")
            :else {:step (second ks) :compare (first ks)}))))

(defn same-compare?
  "Are compares `a` and `b` the same — none (nil or undefined alike), or
  the same suffix?"
  [a b]
  (if (nil? a) (nil? b) (= a b)))

(defn mark-open?
  "Does one of gutter mark m's links, in the md file at `md-path`, lead
  to `side`, the graph shown beside it, compared as `side-compare`?"
  [md-path m side & [side-compare]]
  (boolean (and (some? side)
                (some (fn [l] (and (= side (:path (link-target md-path (:dest l))))
                                   (same-compare? (:compare l) side-compare)))
                      (:links m)))))

(defn link-title
  "A marker's tooltip for link l of the md file at `md-path`."
  [md-path l]
  (str (:label l) " → " (:dest l)
       (when (some? (:compare l)) (str "?compare=" (:compare l)))
       (when (some? (:element l)) (str "#" (:element l)))
       (when (some? (:error (link-target md-path (:dest l)))) " — leaves the served folder")))

(defn downstream-graph?
  "Is root-relative `path` an .edn graph in the folder of the md file at
  `md-path` or below it — a link the page offers to start as a copy?"
  [md-path path]
  (let [p (str path)
        slash (.lastIndexOf (str md-path) "/")
        dir (if (neg? slash) "" (subs md-path 0 (inc slash)))]
    (and (.endsWith (.toLowerCase p) ".edn") (.startsWith p dir))))

(defn match-choices
  "The paths of `files` holding every word of query q, case ignored."
  [files q]
  (let [words (filterv (fn [w] (not= w "")) (.split (.toLowerCase (str q)) (js/RegExp. "\\s+")))]
    (if (empty? words)
      files
      (filterv (fn [f] (let [low (.toLowerCase f)] (every? (fn [w] (.includes low w)) words))) files))))

(defn from-disk
  "Doc text as a textarea holds it: \\r\\n line ends become \\n."
  [text]
  (.replaceAll (str text) "\r\n" "\n"))

(defn to-disk
  "Textarea text as the file had it: \\n back to \\r\\n when it used them."
  [text crlf?]
  (if crlf? (.replaceAll text "\n" "\r\n") text))

(defn md-dirty?
  "Does the doc panel hold text the file doesn't: anything differing
  from what was last loaded or saved (:saved)?"
  [md]
  (and (some? md) (not= (:text md) (or (:saved md) nil))))

(defn adopt-doc
  "Panel state md after taking `fetched` ({:text :version :exists}, as the
  server sent it) as the disk state: shown, nothing unsaved, no conflict."
  [md fetched]
  (let [raw (str (or (:text fetched) ""))
        t (from-disk raw)]
    (assoc md :text t :saved t :base (or (:version fetched) nil)
           :exists (= true (:exists fetched)) :crlf (.includes raw "\r\n")
           :conflict nil :error nil)))

(defn gone-doc
  "Panel state md after its file vanished: a new file again, the text
  kept. Only edits that were unsaved stay unsaved, so closing a panel
  you never touched does not bring a deleted (or moved) file back."
  [md]
  (assoc md :base nil :exists false :conflict nil :error nil))

(defn save-result
  "Panel state md after the save of `text` to `path` answered `out`
  ({:version} on success, else {:error} — with the disk's {:text
  :version :exists} on a conflict). A doc the panel no longer shows
  (closed, or another opened meanwhile) is left alone. What was sent
  becomes :saved, so typing during the save stays unsaved."
  [md path text out]
  (cond
    (or (nil? md) (not= (:path md) path)) md
    ;; a conflict answers with the disk's version too: success is no error
    (and (nil? (:error out)) (some? (:version out)))
    (assoc md :saving false :base (:version out) :saved text
           :exists true :conflict nil :error nil)
    :else
    (cond-> (assoc md :saving false :error (or (:error out) "save failed"))
      (some? (:text out)) (assoc :conflict {:text (:text out) :version (:version out)
                                            :exists (:exists out)}))))

(defn poll-outcome
  "What the doc fetched by a poll means for panel state md: \"same\" (the
  version it is based on), \"gone\" (the file vanished), \"conflict\"
  (it changed under unsaved local edits) or \"take\" (show the disk
  text — nothing unsaved, or the disk now equals the local text)."
  [md fetched]
  (cond
    (= (or (:version fetched) nil) (or (:base md) nil)) "same"
    (not= true (:exists fetched)) "gone"
    (and (md-dirty? md) (not= (from-disk (:text fetched)) (:text md))) "conflict"
    :else "take"))

;; ---- select mode: copy, cut, paste ----

(defn selection-targets
  "The op targets ({:section :id}) of the scene ids of nodes and boxes."
  [ids]
  (mapv elk-target ids))

(defn delete-selection-op
  "The op deleting the nodes and boxes of scene ids `ids` with what the
  boxes hold and the edges touching them — what a cut deletes."
  [ids]
  {:op "delete-selection" :ids (selection-targets ids)})

(defn paste-op
  "The op pasting clipboard text `edn`: into the box `sel` is, else at
  the top level."
  [edn sel]
  (if (= "box" (:kind sel))
    {:op "paste" :edn edn :into (:id (elk-target (:elk-id sel)))}
    {:op "paste" :edn edn}))

;; ---- keyboard chords ----

;; Chords of any length, in the order the toolbar and the pop-out list
;; them (d d last, so Delete ends the row). Each entry maps a selection
;; kind ("node" "edge" "box", "none" with nothing selected, "select" in
;; select mode) to
;; [action label]; the action is what app.cljs dispatches on, the label
;; what the buttons and the pop-out show.
(defn- for-kinds
  "The same [action label] `entry` for each selection kind of `kinds`."
  [kinds entry]
  (zipmap kinds (repeat entry)))

(def ^:private chord-table
  (let [elements ["node" "box"]
        graph ["none" "node" "edge" "box"]]
    [[["e" "1"] {"edge" [["direction" "->"] "→"]}]
     [["e" "2"] {"edge" [["direction" "<-"] "←"]}]
     [["e" "3"] {"edge" [["direction" "<->"] "↔"]}]
     [["e" "4"] {"edge" [["direction" "-"] "—"]}]
     [["c" "s"] {"edge" [["retarget" "source"] "change source"]}]
     [["c" "t"] {"edge" [["retarget" "target"] "change target"]}]
     [["c" "b"] {"node" ["to-box" "turn into box"]}]
     [["c" "n"] {"box" ["to-node" "turn into node"]}]
     [["a" "e"] (for-kinds elements ["add-edge" "add edge"])]
     [["a" "b"] {"node" ["add-to-box" "add to box"] "box" ["add-box-member" "add box"]}]
     [["a" "n"] {"box" ["add-node-member" "add node"]}]
     [["a" "s"] {"node" ["sketch" "sketch"]}]
     [["n" "n" "n"] {"none" ["new-node" "new node"] "node" ["new-connected-node" "new connected node"]
                     "box" ["new-node-in-box" "new node inside"]}]
     [["n" "n" "b"] {"none" ["new-free-box" "new box"] "box" ["new-box-in-box" "new box inside"]}]
     [["n" "n" "s"] (for-kinds elements ["new-sibling" "new sibling node"])]
     [["n" "n" "c"] (for-kinds elements ["new-connected-here" "new connected node, same box"])]
     [["n" "n" "i"] (for-kinds elements ["new-incoming" "new incoming node"])]
     [["n" "n" "e"] {"edge" ["split-edge" "split edge"]}]
     [["n" "b"] (for-kinds elements ["new-box" "wrap in box"])]
     [["r" "r"] (for-kinds elements ["rename" "rename"])]
     [["r" "n"] {"box" ["remove-node-member" "remove node"]}]
     [["r" "b"] {"node" ["remove-from-box" "remove from box"]}]
     [["f" "r"] (for-kinds ["node" "edge" "box"] ["follow-ref" "follow ref"])]
     [["f" "p"] (for-kinds elements ["follow-pair" "follow pair"])]
     [["f" "m"] (for-kinds elements ["open-md" "open md"])]
     [["s" "s"] (for-kinds graph ["select-mode" "select"])]
     [["s" "a"] (for-kinds (conj graph "select") ["select-all" "select all"])]
     [["s" "r"] (for-kinds (conj graph "select") ["select-rect" "select area"])]
     [["y" "y"] {"select" ["copy" "copy"]}]
     [["x" "x"] {"select" ["cut" "cut"]}]
     [["p" "p"] (for-kinds graph ["paste" "paste"])]
     [["d" "d"] (assoc (for-kinds ["node" "edge" "box"] ["delete" "delete"]) "select" ["delete-selected" "delete"])]]))

;; what a group button and a group item in the pop-out are called, by
;; their keys joined with spaces
(def ^:private chord-groups
  {"n" "new" "n n" "new element" "a" "add" "r" "rename / remove"
   "c" "change" "e" "direction" "f" "follow" "f p" "follow pair" "d" "delete"
   "s" "select" "y" "copy" "x" "cut" "p" "paste"})

(defn- kind-key [kind] (if (nil? kind) "none" kind))

(defn- entries
  "The chords open to a selection of `kind` whose working pairs are
  `pairs`, as [keys action label] in table order. With several pairs
  f p turns into a group: f p 1 … f p 9 follow pair n (action
  [\"follow-pair\" index], label file#id); later pairs are followed
  from the inspector."
  [kind pairs]
  (let [n-pairs (count (or pairs []))]
    (vec (mapcat (fn [[ks kinds]]
                   (when-let [[action label] (get kinds (kind-key kind))]
                     (if (and (= action "follow-pair") (> n-pairs 1))
                       (map-indexed (fn [i p] [(conj ks (str (inc i))) ["follow-pair" i] (str (:file p) "#" (:id p))])
                                    (take 9 pairs))
                       [[ks action label]])))
                 chord-table))))

(defn- under?
  "True when chord keys `ks` are longer than `path` and start with it."
  [ks path]
  (and (> (count ks) (count path)) (= path (vec (.slice ks 0 (count path))))))

(defn chord-action
  "The action for chord `path` (keys, [\"n\" \"n\" \"b\"]) with a
  selection of `kind` (nil for none) whose working pairs are `pairs`;
  nil when no chord is exactly `path`."
  [kind path pairs]
  (some (fn [[ks action _]] (when (= ks path) action)) (entries kind pairs)))

(defn chord-prefix?
  "True when `path` is the start of a longer chord for this selection
  whose action `available?` accepts — a group to keep typing (or
  clicking) in, never an empty one."
  [kind path available? pairs]
  (some? (some (fn [[ks action _]] (when (and (under? ks path) (available? action)) true))
               (entries kind pairs))))

(defn chord-for
  "The chord (\"n n b\") that triggers `action` for `kind`, for the
  button hints; nil when none does."
  [kind action]
  (some (fn [[ks kinds]]
          (when (= action (first (get kinds (kind-key kind)))) (.join ks " ")))
        chord-table))

(defn chord-menu
  "The items after the pending keys `path` for a selection of `kind`
  with working `pairs`, keeping only actions `available?` accepts:
  {:keys keys-still-to-type :label .. :action ..} for a chord,
  {:keys [k] :label .. :group true} for a group. A group with a single
  available chord under it shows as that chord; a menu whose only item
  is a group shows that group's items instead, their keys prefixed."
  [kind path available? pairs]
  (let [n (count path)
        leaves (filterv (fn [[ks action _]] (and (under? ks path) (available? action)))
                        (entries kind pairs))
        items (mapv (fn [k]
                      (let [here (filterv (fn [[ks _ _]] (= k (nth ks n))) leaves)]
                        (if (= 1 (count here))
                          (let [[ks action label] (first here)]
                            {:keys (vec (.slice ks n)) :label label :action action})
                          {:keys [k] :label (get chord-groups (.join (conj path k) " ")) :group true})))
                    (distinct (map (fn [[ks _ _]] (nth ks n)) leaves)))]
    (if (and (= 1 (count items)) (= true (:group (first items))))
      (let [k (first (:keys (first items)))]
        (mapv (fn [it] (assoc it :keys (into [k] (:keys it))))
              (chord-menu kind (conj path k) available? pairs)))
      items)))

(defn load-readiness
  "Where the first load stands for a headless export: {:ready true} once a
  graph arrived, {:error msg} when only an error did, nil while waiting."
  [st]
  (cond (some? (:graph st)) {:ready true}
        (some? (:error st)) {:error (:error st)}
        :else nil))

(defn side-readiness
  "Whether the graph beside a slide can go into the PDF as presenting
  draws it — boxes collapsed or not: {:ready true} for a settled scene,
  {:error msg} when the graph failed and there is none, nil while it
  loads or lays out."
  [st]
  (cond (and (some? (:scene st)) (not (:layouting st))) {:ready true}
        (and (nil? (:scene st)) (some? (:error st))) {:error (:error st)}
        :else nil))

(defn print-pages
  "The PDF's pages for `sides`, what each slide of a deck shows beside
  it (nil for nothing): {:slide i :side side :step nil} a slide — a page
  per state of a graph, whose :states each hold its :svg, :width,
  :height and :label, the side drawn in that state. A graph with steps
  has a page per step, its :step {:count \"k / n\" :label}, as
  presenting shows where you are."
  [sides]
  (vec (mapcat (fn [i side]
                 (if-let [states (:states side)]
                   (let [n (count states)]
                     (map-indexed (fn [k s]
                                    {:slide i :side (merge (dissoc side :states) (dissoc s :label))
                                     :step (when (> n 1) {:count (str (inc k) " / " n) :label (:label s)})})
                                  states))
                   [{:slide i :side side :step nil}]))
               (range) sides)))

(defn export-readiness
  "Whether page state st can be exported whole: {:ready true} for a laid
  out scene with no box collapsed, {:error msg} when the page shows an
  error and has nothing laid out — or a failed relayout left a render
  error notice over an older scene — nil while layout is still going."
  [st]
  (let [r (side-readiness st)]
    (cond (and (string? (:notice st)) (.startsWith (:notice st) "Render error"))
          {:error (:notice st)}
          (and (:ready r) (pos? (.-size (:collapsed-boxes st)))) nil
          :else r)))

(defn deck-readiness
  "Where the md page's first load stands for the PDF of its slides:
  {:ready true} once its text arrived, {:error msg} when only an error
  did, nil while waiting."
  [st]
  (cond (string? (:text (:md st))) {:ready true}
        (some? (:error st)) {:error (:error st)}
        :else nil))

(defn layout-landing
  "What a finished layout run may do, given what it started under, `run`,
  and what holds now, `now` — each {:gen the graph generation :seq the
  run's number :key its collapsed set}: :cache its layout (the graph is
  still the one it laid out), :show it (also the newest run, for the set
  shown) and let the layouting indicator go, :idle (the newest run is
  done; an older one finishing leaves the indicator to the newer)."
  [run now]
  (let [same-graph (= (:gen run) (:gen now))
        newest (= (:seq run) (:seq now))]
    {:cache same-graph
     :show (and same-graph newest (= (:key run) (:key now)))
     :idle newest}))
