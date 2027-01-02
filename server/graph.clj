(ns graph
  "Parsed EDN -> normalized, render-ready graph. Shape checks via malli
  (lenient: humanized warning + skip), semantics in plain Clojure. Never
  throws on any input value."
  (:require [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [paths]
            [sketch]
            [themes]))

(def ^:private EdgeShape
  (m/schema [:map [:nodes [:tuple [:or :string :keyword] [:or :string :keyword]]]]))

;; compiled once: m/explain per edge re-interprets the schema and costs
;; ~300x the compiled validator, which dominated normalize at 10k nodes
(def ^:private edge-shape-valid? (m/validator EdgeShape))
(def ^:private edge-shape-explainer (m/explainer EdgeShape))

(def directions
  "Every spelling of an edge :direction -> its canonical keyword."
  {:-> :-> :<- :<- :<-> :<-> :- :-
   "->" :-> "<-" :<- "<->" :<-> "-" :-})

(defn ident->str
  "Coerce a node/box/component identifier to a display string. Keywords lose
  their leading colon but keep their namespace (matching the old
  EDN->cheshire->frontend pipeline); anything else falls back to str."
  [x]
  (if (keyword? x) (subs (str x) 1) (str x)))

(defn- coerce-str [x fallback]
  (ident->str (if (nil? x) fallback x)))

(defn- edge-shape-error
  "nil when the edge matches EdgeShape, else the humanized malli
  explanation rendered as a string; the explainer only runs on failures."
  [e]
  (when-not (edge-shape-valid? e)
    (pr-str (me/humanize (edge-shape-explainer e)))))

(defn- top-level [raw warn! k pred coerce-empty msg]
  (let [v (get raw k)]
    (cond (nil? v) coerce-empty
          (pred v) (if (set? v) (vec v) v)
          :else (do (warn! msg) coerce-empty))))

(defn- boxes-map->seq
  "Map-form boxes {:id {..}} -> uniform {:name :label :attrs} entries: the
  key is the box identity, :name in the value is the display label
  (defaulting to the key), like nodes. Sorted by key so contested
  memberships resolve deterministically (EDN maps above 8 entries do not
  preserve file order)."
  [m warn!]
  (->> (sort-by (fn [[k _]] (ident->str k)) (seq m))
       (keep (fn [[k v]]
               (let [nm (ident->str k)]
                 (cond
                   (nil? v) {:name nm :label nm :attrs {}}
                   (map? v) {:name nm :label (coerce-str (:name v) nm) :attrs v}
                   :else (do (warn! (str "box \"" nm "\": value must be a map, skipped")) nil)))))
       vec))

(defn- boxes-vec->seq
  "Pre-v2 vector-form boxes [{:name ..}] -> uniform {:name :label :attrs}
  entries; :name is both the identity and the display label."
  [boxes-in warn!]
  (->> boxes-in
       (keep-indexed
        (fn [i b]
          (if-not (map? b)
            (do (warn! (str "box " i ": not a map, skipped")) nil)
            (let [nm (coerce-str (:name b) "")]
              (if (str/blank? nm)
                (do (warn! (str "box " i ": missing :name, skipped")) nil)
                {:name nm :label nm :attrs b})))))
       vec))

(defn- edges-map->seq
  "Map-form edges {[:a :b] {..}} -> edge maps with the key as :nodes.
  Sorted by the coerced endpoint pair so edge ids stay stable regardless
  of EDN map iteration order. The sort key is precomputed per entry:
  sort-by recomputes its keyfn on every comparison, which made pr-str
  dominate this function at 10k nodes."
  [m warn!]
  (->> (seq m)
       (mapv (fn [[k v]]
               [(if (vector? k) (pr-str (mapv ident->str k)) (pr-str k)) k v]))
       (sort-by first)
       (keep (fn [[_ k v]]
               (cond
                 (not (and (vector? k) (= 2 (count k))))
                 (do (warn! (str "edge key " (pr-str k) ": must be a 2-element vector, skipped")) nil)

                 (and (some? v) (not (map? v)))
                 (do (warn! (str "edge " (pr-str k) ": value must be a map, skipped")) nil)

                 :else
                 (let [v (or v {})]
                   (when (some? (:nodes v))
                     (warn! (str "edge " (pr-str k) ": :nodes in value ignored (the key defines the endpoints)")))
                   (assoc v :nodes (mapv ident->str k))))))
       vec))

(defn- warn-reversed-pairs!
  "One warning per unordered pair that appears in both orientations —
  usually the same connection written twice."
  [edges-in warn!]
  (let [pairs (keep (fn [e] (when (and (map? e) (vector? (:nodes e)) (= 2 (count (:nodes e))))
                              (mapv ident->str (:nodes e))))
                    edges-in)
        present (set pairs)]
    (doseq [[a b] (distinct pairs)]
      (when (and (not= a b) (contains? present [b a]) (pos? (compare a b)))
        (warn! (str "edges [" b " " a "] and [" a " " b "] describe the same connection"))))))

(defn- build-nodes [nodes-in warn!]
  (reduce-kv
   (fn [acc k v]
     (let [k (ident->str k)
           attrs (if (map? v) v {})]
       (when-not (or (nil? v) (map? v))
         (warn! (str "node \"" k "\": attributes must be a map, using {}")))
       (assoc acc k {:id k
                     :name (coerce-str (:name attrs) k)
                     :type (coerce-str (:type attrs) "")
                     :attrs attrs})))
   {} nodes-in))

(def ^:private sides #{"top" "right" "bottom" "left"})

(def ^:private end-off-max
  "Past this an end sits far beyond any side, which clamps it anyway."
  100000)

(defn- edge-ends
  "{elk-id [side off]}: an edge's ends put on a side — `v`, its :ends,
  holds one per end of its key [a b], `resolved` (each {:eid}), nil for
  an end left free. Malformed, it warns and puts none."
  [v resolved a b warn!]
  (let [end-ok? (fn [x] (or (nil? x)
                            (and (vector? x) (= 2 (count x))
                                 (contains? sides (some-> (first x) ident->str))
                                 (number? (second x)) (<= 0 (second x) end-off-max))))]
    (cond
      (nil? v) {}
      (and (vector? v) (= 2 (count v)) (every? end-ok? v))
      (into {} (keep (fn [[r x]] (when (some? x) [(:eid r) [(ident->str (first x)) (second x)]])))
            (map vector resolved v))
      :else (do (warn! (str "edge [" a " " b "]: :ends must be [end end], each nil or [side offset] — "
                            "side :top, :right, :bottom or :left, offset a number from 0 to " end-off-max " — ignored"))
                {}))))

(defn- build-edges [edges-in nodes box-names warn!]
  (let [warned (atom #{})
        resolve-end
        (fn [x]
          (let [is-node (contains? nodes x)
                is-box (contains? box-names x)]
            (cond
              (and is-node is-box)
              (do (when-not (contains? @warned x)
                    (warn! (str "\"" x "\" names both a node and a box; edges get the node"))
                    (swap! warned conj x))
                  {:name x :eid (str "n:" x)})
              is-node {:name x :eid (str "n:" x)}
              is-box {:name x :eid (str "b:" x)}
              :else nil)))]
    (->> edges-in
         (keep-indexed
          (fn [i e]
            (if-not (map? e)
              (do (warn! (str "edge " i ": not a map, skipped")) nil)
              (if-let [humanized (edge-shape-error e)]
                (do (warn! (str "edge " i ": :nodes must be a vector of exactly 2 node names ("
                                humanized ")"))
                    nil)
                (let [[a0 b0] (:nodes e)
                      a (ident->str a0)
                      b (ident->str b0)
                      ra (resolve-end a)
                      rb (resolve-end b)
                      missing (into [] (keep (fn [[x r]] (when (nil? r) x)))
                                    [[a ra] [b rb]])]
                  (if (seq missing)
                    (do (warn! (str "edge " i " [" a " " b "]: unknown node or box: "
                                    (str/join ", " missing)))
                        nil)
                    (let [dir0 (:direction e)
                          dir (cond
                                (nil? dir0) :-
                                (contains? directions dir0) (get directions dir0)
                                :else (do (warn! (str "edge " i ": unknown direction "
                                                      (pr-str dir0)
                                                      ", treating as undirected"))
                                          :-))
                          [src tgt] (if (= dir :<-) [rb ra] [ra rb])]
                      {:id (str "e" i)
                       :ends (edge-ends (:ends e) [ra rb] a b warn!)
                       :source (:name src)
                       :target (:name tgt)
                       :source-id (:eid src)
                       :target-id (:eid tgt)
                       :arrows {:source (= dir :<->) :target (not= dir :-)}
                       :name (coerce-str (:name e) "")
                       :type (coerce-str (:type e) "")
                       :attrs e})))))))
         vec)))

(defn- build-boxes
  "Uniform {:name :label :attrs} entries -> normalized box maps. :name is
  the identity (referenced by edges and :components), :label the display
  name."
  [entries warn!]
  (first
   (reduce
    (fn [[acc seen] {:keys [name label attrs]}]
      (cond
        (str/blank? name)
        (do (warn! (str "box " (count acc) ": missing :name, skipped"))
            [acc seen])

        (contains? seen name)
        (do (warn! (str "box \"" name "\": duplicate name, later definition skipped"))
            [acc seen])

        :else
        (let [components
              (let [c (:components attrs)]
                (cond (nil? c) []
                      (or (sequential? c) (set? c)) (vec c)
                      :else (do (warn! (str "box \"" name
                                            "\": :components must be a collection, skipped"))
                                [])))]
          [(conj acc {:id (str "b:" name)
                      :name name
                      :label label
                      :type (coerce-str (:type attrs) "")
                      :components components
                      :attrs attrs})
           (conj seen name)])))
    [[] #{}] entries)))

(defn- resolve-membership
  "First box in file order wins; components become prefixed ids."
  [boxes nodes warn!]
  (let [box-names (set (map :name boxes))]
    (reduce
     (fn [[bs parents] box]
       (let [[kept parents]
             (reduce
              (fn [[kept parents] c]
                (let [c (ident->str c)
                      is-node (contains? nodes c)
                      is-box (contains? box-names c)]
                  (cond
                    (and (not is-node) (not is-box))
                    (do (warn! (str "box \"" (:name box) "\": unknown component \"" c "\""))
                        [kept parents])

                    (and is-box (not is-node) (= c (:name box)))
                    (do (warn! (str "box \"" (:name box) "\" cannot contain itself"))
                        [kept parents])

                    :else
                    (let [_ (when (and is-node is-box)
                              (warn! (str "\"" c "\" names both a node and a box; box \""
                                          (:name box) "\" gets the node")))
                          id (if is-node (str "n:" c) (str "b:" c))]
                      (if (contains? parents id)
                        (do (warn! (str "\"" c "\" is already in box \"" (get parents id)
                                        "\"; membership in \"" (:name box) "\" ignored"))
                            [kept parents])
                        [(conj kept id) (assoc parents id (:name box))])))))
              [[] parents] (:components box))]
         [(conj bs (assoc box :components kept)) parents]))
     [[] {}] boxes)))

(defn- break-cycles [boxes parent-of warn!]
  (reduce
   (fn [[bs parents] box]
     (loop [seen #{(:name box)}
            p (get parents (str "b:" (:name box)))]
       (cond
         (nil? p) [bs parents]

         (contains? seen p)
         (let [parent-name (get parents (str "b:" (:name box)))
               child-id (str "b:" (:name box))]
           (warn! (str "box containment cycle: detaching \"" (:name box)
                       "\" from \"" parent-name "\""))
           [(mapv (fn [b]
                    (if (= (:name b) parent-name)
                      (update b :components (fn [cs] (filterv #(not= % child-id) cs)))
                      b))
                  bs)
            (dissoc parents child-id)])

         :else (recur (conj seen p) (get parents (str "b:" p))))))
   [boxes parent-of] boxes))

(defn- ancestor?
  "Is `box-name` a transitive container of the element with prefixed id?"
  [parent-of box-name id]
  (loop [p (get parent-of id)]
    (cond
      (nil? p) false
      (= p box-name) true
      :else (recur (get parent-of (str "b:" p))))))

(defn- drop-containment-edges
  "Remove edges where a box endpoint contains the other endpoint, or both
  endpoints are the same box; warns per dropped edge."
  [edges parent-of warn!]
  (filterv
   (fn [e]
     (let [s (:source-id e)
           t (:target-id e)
           s-box (when (str/starts-with? s "b:") (subs s 2))
           t-box (when (str/starts-with? t "b:") (subs t 2))]
       (cond
         (and (some? s-box) (= s t))
         (do (warn! (str "edge [" (:source e) " " (:target e)
                         "]: a box cannot connect to itself, skipped"))
             false)

         (and (some? s-box) (ancestor? parent-of s-box t))
         (do (warn! (str "edge [" (:source e) " " (:target e) "]: "
                         s-box " contains " (:target e) ", skipped"))
             false)

         (and (some? t-box) (ancestor? parent-of t-box s))
         (do (warn! (str "edge [" (:source e) " " (:target e) "]: "
                         t-box " contains " (:source e) ", skipped"))
             false)

         :else true)))
   edges))

(def ^:private theme-expectations
  {:color "a color (#hex, rgb(), hsl())"
   :percent "a number from 0 to 100"
   :alpha "a number from 0 to 1"})

(defn- theme-value-ok? [kind v]
  (case kind
    :color (and (string? v) (some? (re-matches themes/color-re v)))
    :percent (and (number? v) (<= 0 v 100))
    :alpha (and (number? v) (<= 0 v 1))
    false))

(defn- theme-name
  "The built-in theme keyword a keyword or string names, else nil."
  [x]
  (when (or (keyword? x) (string? x))
    (let [k (keyword (ident->str x))]
      (when (contains? themes/THEMES k) k))))

(defn- theme-key
  "Map keys may be keywords or strings, like identifiers elsewhere."
  [k]
  (if (or (keyword? k) (string? k)) (keyword (ident->str k)) k))

(defn- resolve-theme
  "The file's :theme -> a complete theme map (all themes/KEYS), or nil
  when there is no valid file theme. One warning per problem: an unknown
  name or a non-name non-map drops the theme, an unknown :base falls back
  to light, an unknown key or bad value drops just that key."
  [v warn!]
  (cond
    (nil? v) nil

    (or (keyword? v) (string? v))
    (or (some->> (theme-name v) (get themes/THEMES))
        (do (warn! (str ":theme: unknown theme \"" (ident->str v) "\" (built-in: "
                        (str/join ", " (map name themes/NAMES)) ")"))
            nil))

    (map? v)
    (let [entries (sort-by (fn [[k _]] (str k)) (map (fn [[k x]] [(theme-key k) x]) v))
          b (or (some (fn [[k x]] (when (= k :base) x)) entries) :light)
          base (or (theme-name b)
                   (do (warn! (str ":theme: unknown base \"" (ident->str b) "\", using light"))
                       :light))]
      (reduce (fn [acc [k x]]
                (let [kind (get themes/KEY-KINDS k)]
                  (cond
                    (= k :base) acc
                    (nil? kind) (do (warn! (str ":theme: unknown key " (pr-str k) ", ignored")) acc)
                    (theme-value-ok? kind x) (assoc acc k x)
                    :else (do (warn! (str ":theme " k ": expected " (theme-expectations kind) ", ignored"))
                              acc))))
              (get themes/THEMES base)
              entries))

    :else (do (warn! ":theme must be a theme name or a map, ignoring it") nil)))

(defn- warn-gone-layouts!
  "The grid and the compact and tiled layouts are gone: a :grid on a node
  or box, or a top-level :layout other than layered, warns. A :grid stays
  an ordinary attribute."
  [raw nodes boxes warn!]
  (doseq [n (vals nodes) :when (some? (get-in n [:attrs :grid]))]
    (warn! (str "node \"" (:id n) "\": :grid no longer places anything (the grid layout is gone), ignored")))
  (doseq [b boxes :when (some? (get-in b [:attrs :grid]))]
    (warn! (str "box \"" (:name b) "\": :grid no longer places anything (the grid layout is gone), ignored")))
  (let [v (:layout raw)]
    (when-not (or (nil? v) (= "layered" (when (or (keyword? v) (string? v)) (ident->str v))))
      (warn! (str ":layout " (pr-str v) ": every graph is laid out layered now, ignored")))))

(def ^:private pos-max
  "A cell beyond this would put an element a few million pixels out."
  10000)

(defn- resolve-positions
  "[nodes boxes] with each node's and box's :pos [col row] — its cell in
  a manual layout, counted inside its box for a nested one — kept as
  :pos. Malformed, or nested in a box that isn't placed by a :pos
  itself, it warns and is ignored."
  [nodes boxes parent-of warn!]
  (let [raw (into {} (concat (map (fn [n] [(str "n:" (:id n)) ["node" (:id n) (get-in n [:attrs :pos])]]) (vals nodes))
                             (map (fn [b] [(:id b) ["box" (:name b) (get-in b [:attrs :pos])]]) boxes)))
        well-formed? (fn [v] (and (vector? v) (= 2 (count v)) (every? #(and (integer? %) (<= 0 % pos-max)) v)))
        ;; does element `pid` keep its :pos: well formed, and its box, if
        ;; any, keeps one too
        kept (memoize (fn kept [pid]
                        (let [[_ _ v] (get raw pid)
                              box (get parent-of pid)]
                          (and (well-formed? v) (or (nil? box) (kept (str "b:" box)))))))
        pos-of (fn [pid]
                 (let [[kind nm v] (get raw pid)
                       box (get parent-of pid)]
                   (cond
                     (nil? v) nil
                     (not (well-formed? v))
                     (do (warn! (str kind " \"" nm "\": :pos must be [col row], whole numbers from 0 to "
                                     pos-max ", ignored"))
                         nil)
                     (not (kept pid))
                     (do (warn! (str kind " \"" nm "\": :pos inside box \"" box "\" needs \"" box
                                     "\" placed by a :pos too, ignored"))
                         nil)
                     :else v)))]
    [(update-vals nodes (fn [n] (if-let [v (pos-of (str "n:" (:id n)))] (assoc n :pos v) n)))
     (mapv (fn [b] (if-let [v (pos-of (:id b))] (assoc b :pos v) b)) boxes)]))

(defn- warn-bad-highlights!
  "A :highlight that is neither true nor false warns; the page draws
  only true."
  [nodes boxes edges warn!]
  (let [bad? (fn [attrs] (and (contains? attrs :highlight) (not (boolean? (:highlight attrs)))))
        msg ": :highlight must be true or false, ignored"]
    (doseq [n (sort-by :id (vals nodes)) :when (bad? (:attrs n))]
      (warn! (str "node \"" (:id n) "\"" msg)))
    (doseq [e edges :when (bad? (:attrs e))]
      (warn! (str "edge [" (str/join " " (:nodes (:attrs e))) "]" msg)))
    (doseq [b boxes :when (bad? (:attrs b))]
      (warn! (str "box \"" (:name b) "\"" msg)))))

(defn- warn-bad-sketches!
  "What of the nodes' :sketch can't show as written, and a sketch on a
  box or edge."
  [nodes boxes edges warn!]
  (doseq [{:keys [id attrs]} (sort-by :id (vals nodes))
          :let [objs (sketch/objects attrs)
                warn! (fn [& parts] (warn! (apply str "node \"" id "\": " parts)))
                {:keys [sketch-size sketch-ratio sketch-scale sync image]} attrs]
          :when (some? objs)]
    (doseq [[i o] (map-indexed vector objs)
            :let [at (str ":sketch object " (inc i) ": ")]]
      (if-let [why (sketch/problem o)]
        (warn! at why "; not drawn")
        (do (when-not (or (nil? (:color o)) (theme-value-ok? :color (:color o)))
              (warn! at ":color must be a color like \"#1971c2\""))
            (when-not (or (nil? (:font-size o)) (and (number? (:font-size o)) (pos? (:font-size o))))
              (warn! at ":font-size must be a number above 0")))))
    (when-not (or (nil? sketch-size) (sketch/size? sketch-size))
      (warn! ":sketch-size must be [width height] in pixels, whole numbers from " sketch/MIN-PIXELS " to " sketch/MAX-PIXELS "; shown at "
             (str/join " × " (sketch/size attrs))))
    (when-not (or (nil? sketch-ratio) (sketch/ratio? sketch-ratio))
      (warn! ":sketch-ratio must be [width height] like [16 9], whole numbers from 1 to 100, neither over ten times the other; shown as "
             (str/join ":" (sketch/ratio attrs))))
    (when-not (or (nil? sketch-scale) (sketch/scale? sketch-scale))
      (warn! ":sketch-scale must be one of " (str/join ", " (map (fn [[n]] (str ":" n)) sketch/SCALES))))
    (when (and (sketch/size? sketch-size) (or (some? sketch-ratio) (some? sketch-scale)))
      (warn! "the :sketch-size counts, not the :sketch-ratio or :sketch-scale"))
    (when-not (or (nil? sync) (sketch/sync-path? sync))
      (warn! ":sync must name a .png or .svg file"))
    (when (and (string? image) (paths/picture-path? (str/trim image)))
      (warn! "the :sketch shows instead of the :image")))
  (doseq [[kind nm attrs] (concat (map (fn [b] ["box " (pr-str (:name b)) (:attrs b)]) boxes)
                                  (map (fn [e] ["edge " (str "[" (:source e) " " (:target e) "]") (:attrs e)]) edges))
          :when (some? (sketch/objects attrs))]
    (warn! (str kind nm ": :sketch shows in nodes only"))))

(defn normalize [raw]
  (let [warnings (atom [])
        warn! (fn [msg] (swap! warnings conj msg))
        raw (if (map? raw)
              raw
              (do (when (some? raw) (warn! "root must be a map, ignoring content")) {}))
        nodes-in (top-level raw warn! :nodes map? {} ":nodes must be a map, ignoring it")
        edges-in (let [e (:edges raw)]
                   (if (map? e)
                     (edges-map->seq e warn!)
                     (top-level raw warn! :edges #(or (sequential? %) (set? %)) []
                                ":edges must be a map or vector, ignoring it")))
        boxes-in (let [b (:boxes raw)]
                   (if (map? b)
                     (boxes-map->seq b warn!)
                     (boxes-vec->seq
                      (top-level raw warn! :boxes #(or (sequential? %) (set? %)) []
                                 ":boxes must be a map or vector, ignoring it")
                      warn!)))
        _ (warn-reversed-pairs! edges-in warn!)
        nodes (build-nodes nodes-in warn!)
        boxes0 (build-boxes boxes-in warn!)
        edges0 (build-edges edges-in nodes (set (map :name boxes0)) warn!)
        [boxes1 parents1] (resolve-membership boxes0 nodes warn!)
        [boxes parent-of] (break-cycles boxes1 parents1 warn!)
        edges (drop-containment-edges edges0 parent-of warn!)
        _ (warn-gone-layouts! raw nodes boxes warn!)
        [nodes boxes] (resolve-positions nodes boxes parent-of warn!)
        _ (warn-bad-highlights! nodes boxes edges warn!)
        _ (warn-bad-sketches! nodes boxes edges warn!)
        theme (resolve-theme (:theme raw) warn!)
        ;; the built-in's name when the file names one (the page's theme
        ;; menu can rewrite that); a :theme map is custom and has none
        built-in (when (and (some? theme) (not (map? (:theme raw))))
                   (name (theme-name (:theme raw))))]
    (cond-> {:nodes nodes
             :edges edges
             :boxes boxes
             :parent-of parent-of
             :warnings @warnings}
      (some? theme) (assoc :theme theme)
      (some? built-in) (assoc :theme-name built-in))))
