(ns simpleviz.editor-test
  (:require ["node:test" :refer [test]]
            ["node:assert/strict$default" :as assert]
            [simpleviz.editor :refer [target set-attr-op del-attr-op
                                      value->edn-text scalar?
                                      delete-op direction-op pick-ops
                                      add-node-ops add-connected-ops wrap-in-box-ops
                                      edit-body create-body rename-op blur-text retarget-end
                                      chord-action chord-prefix? chord-for chord-menu
                                      add-node-in-box-ops box-remove-op
                                      name->id derived-id named-edge-ops creation-ops parse-entry
                                      parse-nav nav-query follow-url step-view crumb-url ref-of banner-visible?
                                      theme-menu top-box-of load-readiness export-readiness deck-readiness side-readiness print-pages layout-landing
                                      md-target from-disk to-disk md-dirty? adopt-doc gone-doc poll-outcome save-result
                                      parent-box split-parent doc-kind link-target line-markers link-title
                                      with-side with-slide mark-open? with-compare follow-compare
                                      downstream-graph? match-choices find-element boxes-around
                                      selection-targets paste-op delete-selection-op]]
            [paths :refer [resolve-ref]]))

(test "target maps selection payloads to op targets"
  (fn []
    (assert/deepEqual (target {:kind "node" :elk-id "n:web"})
                      {:section "nodes" :id "web"})
    (assert/deepEqual (target {:kind "box" :elk-id "b:grp"})
                      {:section "boxes" :id "grp"})
    (assert/deepEqual (target {:kind "edge" :source "a" :target "b"})
                      {:section "edges" :id ["a" "b"]})))

(test "target keys an edge by the file's pair order, not the displayed one"
  (fn []
    ;; a :<- edge is displayed flipped (source b, target a) but its key in
    ;; the file is still [a b], which is what the server looks up
    (assert/deepEqual (target {:kind "edge" :source "b" :target "a"
                               :attrs {:direction "<-" :nodes ["a" "b"]}})
                      {:section "edges" :id ["a" "b"]})))

(test "retarget-end names the file-key end behind the displayed one"
  (fn []
    (assert/equal (retarget-end {:attrs {:direction "->"}} "source") "source")
    (assert/equal (retarget-end {:attrs {:direction "<-"}} "source") "target")
    (assert/equal (retarget-end {:attrs {:direction "<-"}} "target") "source")))

(test "set-attr-op carries EDN text and fallback flag"
  (fn []
    (assert/deepEqual (set-attr-op {:section "nodes" :id "web"} "name" "\"X\"" true)
                      {:op "set-attr" :section "nodes" :id "web"
                       :attr "name" :value "\"X\"" :fallback true})))

(test "del-attr-op shape"
  (fn []
    (assert/deepEqual (del-attr-op {:section "nodes" :id "web"} "lang")
                      {:op "del-attr" :section "nodes" :id "web" :attr "lang"})))

(test "value->edn-text passes strings through raw"
  (fn []
    (assert/equal (value->edn-text "hello") "hello")
    (assert/equal (value->edn-text "with \"quotes\"") "with \"quotes\"")))

(test "value->edn-text renders keyword-keyed maps with a leading colon"
  (fn []
    (assert/equal (value->edn-text {:lang "clojure"}) "{:lang \"clojure\"}")
    (assert/equal (value->edn-text 42) "42")
    (assert/equal (value->edn-text true) "true")))

(test "value->edn-text recurses through a nested vector of maps"
  (fn []
    (assert/equal (value->edn-text [{:a 1} {:b "x"}])
                  "[{:a 1} {:b \"x\"}]")))

(test "scalar? is false for collections, true otherwise"
  (fn []
    (assert/equal (scalar? "x") true)
    (assert/equal (scalar? 1) true)
    (assert/equal (scalar? nil) true)
    (assert/equal (scalar? [1 2]) false)
    (assert/equal (scalar? {:a 1}) false)))




(test "delete-op and direction-op shapes"
  (fn []
    (assert/deepEqual (delete-op {:section "nodes" :id "web"})
                      {:op "delete" :section "nodes" :id "web"})
    (assert/deepEqual (direction-op {:section "edges" :id ["a" "b"]} "<->")
                      {:op "set-direction" :edge ["a" "b"] :direction "<->"})))

(test "pick-ops builds ops only for valid targets"
  (fn []
    ;; retarget: any node or box works
    (assert/deepEqual (pick-ops {:mode "retarget" :edge ["a" "b"] :end "target"}
                                {:kind "node" :id "n:c"})
                      [{:op "retarget-edge" :edge ["a" "b"] :end "target" :to "c"}])
    ;; into-box: only boxes are valid
    (assert/equal (pick-ops {:mode "into-box" :member "web"} {:kind "node" :id "n:x"}) nil)
    ;; a box picking itself as its new box is no target (the server refuses it anyway)
    (assert/equal (pick-ops {:mode "into-box" :member "grp"} {:kind "box" :id "b:grp"}) nil)
    (assert/deepEqual (pick-ops {:mode "into-box" :member "web"} {:kind "box" :id "b:grp"})
                      [{:op "box-add" :box "grp" :member "web"}])
    ;; box-take node: only nodes
    (assert/deepEqual (pick-ops {:mode "box-take" :box "grp" :want "node"}
                                {:kind "node" :id "n:web"})
                      [{:op "box-add" :box "grp" :member "web"}])
    (assert/equal (pick-ops {:mode "box-take" :box "grp" :want "box"}
                            {:kind "box" :id "b:grp"}) nil)   ; itself: invalid
    (assert/deepEqual (pick-ops {:mode "box-take" :box "grp" :want "box"}
                                {:kind "box" :id "b:other"})
                      [{:op "box-add" :box "grp" :member "other"}])))

(test "pick-ops ignores a collapse-button hit — no valid target, keep picking"
  (fn []
    (assert/equal (pick-ops {:mode "retarget" :edge ["a" "b"] :end "source"}
                            {:kind "collapse-button" :box-id "b:grp"})
                  nil)
    (assert/equal (pick-ops {:mode "into-box" :member "web"}
                            {:kind "collapse-button" :box-id "b:grp"})
                  nil)
    (assert/equal (pick-ops {:mode "box-take" :box "grp" :want "node"}
                            {:kind "collapse-button" :box-id "b:grp"})
                  nil)))

(test "add-connected-ops and wrap-in-box-ops name the new element"
  (fn []
    (assert/deepEqual (add-connected-ops "api" "db" "DB")
                      [{:op "add-node" :id "db"}
                       {:op "set-attr" :section "nodes" :id "db" :attr "name" :value "\"DB\"" :fallback false}
                       {:op "add-edge" :from "api" :to "db" :direction "->"}])
    ;; one atomic server op: the member leaves its old parent for the new box
    (assert/deepEqual (wrap-in-box-ops "api" "backend" "Backend")
                      [{:op "wrap" :box "backend" :member "api"}
                       {:op "set-attr" :section "boxes" :id "backend" :attr "name" :value "\"Backend\"" :fallback false}])))

(test "edit-body routes ops to the chosen file"
  (fn []
    (assert/deepEqual (edit-body "old" [{:op "undo"}])
                      {:file "old" :ops [{:op "undo"}]})))

(test "create-body names the followed file and the side being edited"
  (fn []
    (assert/deepEqual (create-body "new" "sub/api.edn")
                      {:file "new" :path "sub/api.edn"})))

(test "add-node-ops creates a free-standing node and names it"
  (fn []
    (assert/deepEqual (add-node-ops "cache" "Cache")
                      [{:op "add-node" :id "cache"}
                       {:op "set-attr" :section "nodes" :id "cache" :attr "name" :value "\"Cache\"" :fallback false}])))

(test "creation-ops: what the toolbar prompt submits, or nil to keep it open"
  (fn []
    (let [node (creation-ops {:for "node" :text " Web Server "} nil)]
      (assert/deepEqual node {:ops (add-node-ops "web-server" "Web Server") :focus "n:web-server"}))
    ;; a numeric-looking name is still text
    (assert/deepEqual (:ops (creation-ops {:for "node" :text "2024"} nil))
                      [{:op "add-node" :id "2024"}
                       {:op "set-attr" :section "nodes" :id "2024" :attr "name" :value "\"2024\"" :fallback false}])
    (assert/deepEqual (creation-ops {:for "connect" :text "DB"} {:section "nodes" :id "api"})
                      {:ops (add-connected-ops "api" "db" "DB") :focus "n:db"})
    (assert/deepEqual (creation-ops {:for "inbox" :text "DB"} {:section "boxes" :id "grp"})
                      {:ops (add-node-in-box-ops "grp" "db" "DB") :focus "n:db"})
    (assert/deepEqual (creation-ops {:for "newbox" :text "Back end"} {:section "nodes" :id "api"})
                      {:ops (wrap-in-box-ops "api" "back-end" "Back end") :focus "b:back-end"})
    ;; nothing usable in the name: the prompt stays open
    (assert/ok (nil? (creation-ops {:for "node" :text "((("} nil)))
    (assert/ok (nil? (creation-ops {:for "connect" :text ""} {:section "nodes" :id "api"})))
    ;; an edge prompt carries the pick's ops; an empty name creates it unnamed
    (let [edge [{:op "add-edge" :from "api" :to "db" :direction "->"}]]
      (assert/deepEqual (creation-ops {:for "edge" :ops edge :text "Calls"} {:section "nodes" :id "api"})
                        {:ops (named-edge-ops edge "Calls") :focus nil})
      (assert/deepEqual (creation-ops {:for "edge" :ops edge :text ""} nil)
                        {:ops edge :focus nil}))))

(test "parse-entry splits a prompt into name and type at the first ::"
  (fn []
    (assert/deepEqual (parse-entry "Web Server") {:name "Web Server" :type nil})
    (assert/deepEqual (parse-entry " Web Server :: service ") {:name "Web Server" :type "service"})
    (assert/deepEqual (parse-entry "a::b::c") {:name "a" :type "b::c"})
    ;; an empty type is no type; an empty name is still no name
    (assert/deepEqual (parse-entry "Web::") {:name "Web" :type nil})
    (assert/deepEqual (parse-entry "::service") {:name "" :type "service"})))

(test "creation-ops with name::type also sets the type"
  (fn []
    (assert/deepEqual (creation-ops {:for "node" :text "Web Server::frontend"} nil)
                      {:ops [{:op "add-node" :id "web-server"}
                             {:op "set-attr" :section "nodes" :id "web-server" :attr "name" :value "\"Web Server\"" :fallback false}
                             {:op "set-attr" :section "nodes" :id "web-server" :attr "type" :value "\"frontend\"" :fallback false}]
                       :focus "n:web-server"})
    (assert/deepEqual (:ops (creation-ops {:for "newbox" :text "Backend :: zone"} {:section "nodes" :id "api"}))
                      [{:op "wrap" :box "backend" :member "api"}
                       {:op "set-attr" :section "boxes" :id "backend" :attr "name" :value "\"Backend\"" :fallback false}
                       {:op "set-attr" :section "boxes" :id "backend" :attr "type" :value "\"zone\"" :fallback false}])
    (assert/deepEqual (:ops (creation-ops {:for "inbox" :text "DB::database"} {:section "boxes" :id "grp"}))
                      [{:op "add-node" :id "db"}
                       {:op "set-attr" :section "nodes" :id "db" :attr "name" :value "\"DB\"" :fallback false}
                       {:op "box-add" :box "grp" :member "db"}
                       {:op "set-attr" :section "nodes" :id "db" :attr "type" :value "\"database\"" :fallback false}])
    ;; a type alone does not make a node: no name, no id
    (assert/ok (nil? (creation-ops {:for "node" :text "::service"} nil)))
    ;; an edge may carry only a type
    (let [edge [{:op "add-edge" :from "api" :to "db" :direction "->"}]]
      (assert/deepEqual (:ops (creation-ops {:for "edge" :ops edge :text "Calls::http"} nil))
                        [{:op "add-edge" :from "api" :to "db" :direction "->"}
                         {:op "set-attr" :section "edges" :id ["api" "db"] :attr "name" :value "\"Calls\"" :fallback false}
                         {:op "set-attr" :section "edges" :id ["api" "db"] :attr "type" :value "\"http\"" :fallback false}])
      (assert/deepEqual (:ops (creation-ops {:for "edge" :ops edge :text "::http"} nil))
                        [{:op "add-edge" :from "api" :to "db" :direction "->"}
                         {:op "set-attr" :section "edges" :id ["api" "db"] :attr "type" :value "\"http\"" :fallback false}]))))

(test "named-edge-ops appends the edge name to an add-edge op, unless blank"
  (fn []
    (let [edge [{:op "add-edge" :from "api" :to "db" :direction "->"}]]
      (assert/deepEqual (named-edge-ops edge "Calls")
                        [{:op "add-edge" :from "api" :to "db" :direction "->"}
                         {:op "set-attr" :section "edges" :id ["api" "db"] :attr "name" :value "\"Calls\"" :fallback false}])
      (assert/deepEqual (named-edge-ops edge "  ") edge))))

(test "pick-ops connect mode wires an edge to a node or box, never itself"
  (fn []
    (assert/deepEqual (pick-ops {:mode "connect" :from "api"} {:kind "node" :id "n:db"})
                      [{:op "add-edge" :from "api" :to "db" :direction "->"}])
    (assert/deepEqual (pick-ops {:mode "connect" :from "api"} {:kind "box" :id "b:grp"})
                      [{:op "add-edge" :from "api" :to "grp" :direction "->"}])
    (assert/ok (nil? (pick-ops {:mode "connect" :from "api"} {:kind "node" :id "n:api"})))
    (assert/ok (nil? (pick-ops {:mode "connect" :from "api"} {:kind "edge" :id "e0"})))))

(test "rename-op carries the target and the new id"
  (fn []
    (assert/deepEqual (rename-op {:section "nodes" :id "web"} "  gateway ")
                      {:section "nodes" :id "web" :op "rename" :to "gateway"})))

(test "name->id lowercases and dashes out illegal id characters"
  (fn []
    (assert/equal (name->id "Web Server") "web-server")
    (assert/equal (name->id "  Web   Server (v2) ") "web-server-v2")
    ;; characters the server accepts in a keyword survive untouched
    (assert/equal (name->id "api.v1/Users?") "api.v1/users?")
    ;; a legal dash next to generated ones still collapses to one
    (assert/equal (name->id "API - Gateway") "api-gateway")
    (assert/equal (name->id "Web -- Server") "web-server")
    (assert/equal (name->id "Ünïcode ünd Umlaute") "n-code-nd-umlaute")
    (assert/equal (name->id "(((") "")
    (assert/equal (name->id "") "")))

(test "derived-id is the id a name edit should rename to, or nil"
  (fn []
    (assert/equal (derived-id {:section "nodes" :id "web"} "Web Server") "web-server")
    (assert/equal (derived-id {:section "boxes" :id "grp"} "Backend") "backend")
    ;; already that id: nothing to rename
    (assert/ok (nil? (derived-id {:section "nodes" :id "web-server"} "Web Server")))
    ;; nothing legal left in the name: keep the id
    (assert/ok (nil? (derived-id {:section "nodes" :id "web"} "(((")))
    ;; edges have no id
    (assert/ok (nil? (derived-id {:section "edges" :id ["a" "b"]} "Calls")))))

(test "blur-text yields the pending text only for the field still being edited"
  (fn []
    (assert/ok (nil? (blur-text nil "$id")))
    (assert/ok (nil? (blur-text {:attr "name" :text "x"} "$id")))
    (assert/equal (blur-text {:attr "$id" :text " gw "} "$id") " gw ")))

(test "pick-ops box-drop accepts only a node whose parent is the box"
  (fn []
    (let [pick {:mode "box-drop" :box "g"}]
      (assert/deepEqual (pick-ops pick {:kind "node" :id "n:a" :parent "g"})
                        [{:op "box-remove" :box "g" :member "a"}])
      (assert/ok (nil? (pick-ops pick {:kind "node" :id "n:a" :parent "other"})))
      (assert/ok (nil? (pick-ops pick {:kind "node" :id "n:a"})))
      (assert/ok (nil? (pick-ops pick {:kind "box" :id "b:x" :parent "g"}))))))

(test "add-node-in-box-ops and box-remove-op"
  (fn []
    (assert/deepEqual (add-node-in-box-ops "g" "n1" "N1")
                      [{:op "add-node" :id "n1"}
                       {:op "set-attr" :section "nodes" :id "n1" :attr "name" :value "\"N1\"" :fallback false}
                       {:op "box-add" :box "g" :member "n1"}])
    (assert/deepEqual (box-remove-op "g" "a")
                      [{:op "box-remove" :box "g" :member "a"}])))

(test "resolve-ref joins a ref onto the directory of the current file"
  (fn []
    (assert/equal (resolve-ref "root.edn" "sub/api.edn") "sub/api.edn")
    (assert/equal (resolve-ref "sub/api.edn" "deep/db.edn") "sub/deep/db.edn")
    (assert/equal (resolve-ref "sub/api.edn" "../root.edn") "root.edn")
    (assert/equal (resolve-ref "sub/deep/db.edn" "../../root.edn") "root.edn")
    (assert/equal (resolve-ref "root.edn" "./sub//api.edn") "sub/api.edn")
    ;; climbing above the root, absolute and empty refs resolve to nothing
    (assert/ok (nil? (resolve-ref "root.edn" "../x.edn")))
    (assert/ok (nil? (resolve-ref "sub/api.edn" "../../x.edn")))
    (assert/ok (nil? (resolve-ref "root.edn" "/etc/passwd")))
    (assert/ok (nil? (resolve-ref "root.edn" "C:/x.edn")))
    (assert/ok (nil? (resolve-ref "root.edn" "  ")))
    (assert/ok (nil? (resolve-ref "root.edn" nil)))))

(test "nav-query and parse-nav round-trip file and trail, commas included"
  (fn []
    (assert/equal (nav-query nil []) "")
    (assert/equal (nav-query "sub/api.edn" []) "?file=sub%2Fapi.edn")
    (assert/deepEqual (parse-nav "") {:file nil :trail []})
    (assert/deepEqual (parse-nav "?file=sub%2Fapi.edn") {:file "sub/api.edn" :trail []})
    (let [q (nav-query "sub/deep/db.edn" [{:path "root.edn"} {:path "a,b.edn"}])]
      (assert/deepEqual (parse-nav q) {:file "sub/deep/db.edn" :trail [{:path "root.edn"} {:path "a,b.edn"}]}))))

(test "follow-url appends the current file to the trail; crumb-url truncates it"
  (fn []
    (assert/deepEqual (parse-nav (follow-url "root.edn" [] "sub/api.edn"))
                      {:file "sub/api.edn" :trail [{:path "root.edn"}]})
    (assert/deepEqual (parse-nav (follow-url "sub/api.edn" [{:path "root.edn"}] "sub/deep/db.edn"))
                      {:file "sub/deep/db.edn" :trail [{:path "root.edn"} {:path "sub/api.edn"}]})
    (assert/deepEqual (parse-nav (crumb-url [{:path "root.edn"} {:path "sub/api.edn"}] 0))
                      {:file "root.edn" :trail []})
    (assert/deepEqual (parse-nav (crumb-url [{:path "root.edn"} {:path "sub/api.edn"}] 1))
                      {:file "sub/api.edn" :trail [{:path "root.edn"}]})))

(test "crumb-url back to an md page shows the graph after it beside it again"
  (fn []
    ;; full view of the side graph: the md page is the last crumb
    (assert/deepEqual (parse-nav (crumb-url [{:path "intro.md"}] 0 "demo.edn"))
                      {:file "intro.md" :trail [] :side "demo.edn"})
    ;; further on, the entry after the crumb
    (assert/deepEqual (parse-nav (crumb-url [{:path "intro.md"} {:path "demo.edn"}] 0 "api/internals.edn"))
                      {:file "intro.md" :trail [] :side "demo.edn"})
    ;; an md file after it opened in its place: nothing beside
    (assert/deepEqual (parse-nav (crumb-url [{:path "intro.md"}] 0 "api/notes.md"))
                      {:file "intro.md" :trail []})
    ;; a graph crumb stays alone
    (assert/deepEqual (parse-nav (crumb-url [{:path "root.edn"}] 0 "sub/api.edn"))
                      {:file "root.edn" :trail []})))

(test "ref-of yields the selection's string :ref, else nil"
  (fn []
    (assert/equal (ref-of {:kind "node" :attrs {:ref "sub/api.edn"}}) "sub/api.edn")
    (assert/ok (nil? (ref-of {:kind "node" :attrs {:ref "  "}})))
    (assert/ok (nil? (ref-of {:kind "node" :attrs {:ref 3}})))
    (assert/ok (nil? (ref-of {:kind "node" :attrs {}})))
    (assert/ok (nil? (ref-of {:kind "edge"})))))

(test "ref-of reads another key the same way"
  (fn []
    (assert/equal (ref-of {:kind "box" :attrs {:md-ref "docs/spec.md"}} :md-ref) "docs/spec.md")
    (assert/ok (nil? (ref-of {:kind "box" :attrs {:ref "sub/api.edn"}} :md-ref)))
    (assert/ok (nil? (ref-of {:kind "node" :attrs {:md-ref " "}} :md-ref)))))

(test "focus rides along in the URL, and only when there is one"
  (fn []
    (assert/equal (nav-query "views/d.edn" [{:path "o.edn"}] "n:api-svc")
                  "?file=views%2Fd.edn&trail=o.edn&focus=n%3Aapi-svc")
    (assert/deepEqual (parse-nav "?file=views%2Fd.edn&trail=o.edn&focus=n%3Aapi-svc")
                      {:file "views/d.edn" :trail [{:path "o.edn"}] :focus "n:api-svc"})
    (assert/deepEqual (parse-nav "?file=a.edn") {:file "a.edn" :trail []})
    (assert/equal (follow-url "o.edn" [] "views/d.edn" "b:grp")
                  "?file=views%2Fd.edn&trail=o.edn&focus=b%3Agrp")
    (assert/equal (follow-url "o.edn" [] "x.edn") "?file=x.edn&trail=o.edn")))

(test "theme-menu shows your theme unless the file sets its own (#115)"
  (fn []
    (let [mine (theme-menu {:editable true} "nord")
          os (theme-menu {:editable true} nil)
          named (theme-menu {:theme {:bg "#000"} :theme-name "dracula" :editable true} "nord")
          custom (theme-menu {:theme {:bg "#000"}} "nord")]
      ;; no :theme in the file: the menu is yours, "" = follow the OS
      (assert/equal (:value mine) "nord")
      (assert/equal (:disabled mine) false)
      (assert/equal (:file mine) false)
      (assert/equal (:value os) "")
      ;; the file's :theme wins, whether a built-in or a custom map
      (assert/equal (:value named) "dracula")
      (assert/equal (:disabled named) true)
      (assert/equal (:file named) true)
      (assert/equal (:value custom) "custom")
      (assert/equal (:disabled custom) true)
      (assert/equal (:file custom) true))))

(test "top-box-of walks a scene id up to its outermost box"
  (fn []
    (let [parent-of {"n:api" "inner" "b:inner" "outer" "n:solo" "outer"}]
      (assert/equal (top-box-of parent-of "n:api") "outer")
      (assert/equal (top-box-of parent-of "b:inner") "outer")
      (assert/equal (top-box-of parent-of "n:solo") "outer")
      (assert/ok (nil? (top-box-of parent-of "n:free")) "a node in no box")
      (assert/ok (nil? (top-box-of parent-of "b:outer")) "a top-level box has no ancestor")
      (assert/ok (nil? (top-box-of nil "n:api")) "no parent-of at all"))))

(def ^:private LINKED
  {:nodes {"web" {} "api" {} "a,b" {} "both" {}}
   :boxes [{:name "core"} {:name "both"}]
   :edges [{:id "e0" :source "web" :target "api" :source-id "n:web" :target-id "n:api"}
           {:id "e1" :source "core" :target "web" :source-id "b:core" :target-id "n:web"}]
   :parent-of {"n:api" "inner" "b:inner" "core" "n:web" "edge"}})

(test "find-element: the scene id a link's #element names"
  (fn []
    (assert/equal (find-element LINKED "api") "n:api")
    (assert/equal (find-element LINKED "core") "b:core")
    (assert/equal (find-element LINKED "both") "n:both" "a node before a box, as an edge's ends have it")
    (assert/equal (find-element LINKED "web,api") "e0")
    (assert/equal (find-element LINKED "api,web") "e0" "whatever the order")
    (assert/equal (find-element LINKED "core,web") "e1" "an end may be a box")
    (assert/equal (find-element LINKED "a,b") "n:a,b" "an id with a comma")
    (assert/ok (nil? (find-element LINKED "nope")))
    (assert/ok (nil? (find-element LINKED "toString")) "no id of the file")
    (assert/ok (nil? (find-element LINKED "api,core")) "no such edge")))

(test "boxes-around: every box an element's scene item needs open"
  (fn []
    (assert/deepEqual (vec (sort (boxes-around LINKED "n:api"))) ["core" "inner"])
    (assert/deepEqual (vec (boxes-around LINKED "b:core")) [])
    (assert/deepEqual (vec (sort (boxes-around LINKED "e0"))) ["core" "edge" "inner"] "both ends' boxes")))

(test "a dismissed banner stays hidden until its text changes (#111)"
  (fn []
    (assert/equal (banner-visible? "a\nb" nil) true)
    (assert/equal (banner-visible? "a\nb" "a\nb") false)
    (assert/equal (banner-visible? "a\nc" "a\nb") true)
    (assert/equal (banner-visible? "" nil) false)
    (assert/equal (banner-visible? nil nil) false)))

(test "load-readiness waits for a graph or an error"
  (fn []
    (assert/ok (nil? (load-readiness {:graph nil :error nil})))
    (assert/equal (:ready (load-readiness {:graph {:nodes {}} :error nil})) true)
    (assert/equal (:error (load-readiness {:graph nil :error "Graph error: x"})) "Graph error: x")))

(test "export-readiness wants a settled, fully expanded scene"
  (fn []
    (let [base {:scene {:items []} :layouting false :collapsed-boxes (js/Set.) :error nil}]
      (assert/equal (:ready (export-readiness base)) true)
      (assert/ok (nil? (export-readiness (assoc base :layouting true))))
      (assert/ok (nil? (export-readiness (assoc base :collapsed-boxes (js/Set. ["a"])))))
      (assert/ok (nil? (export-readiness (assoc base :scene nil))))
      (assert/equal (:error (export-readiness (assoc base :scene nil :error "Render error: x")))
                    "Render error: x")
      ;; with a scene, an error is a leftover notice, not a failure
      (assert/equal (:ready (export-readiness (assoc base :error "old"))) true))))

(test "export-readiness fails when the expanding relayout did"
  ;; relayout! keeps the old (collapsed) scene and reports a notice
  (fn []
    (let [base {:scene {:items []} :layouting false :collapsed-boxes (js/Set.) :error nil}]
      (assert/equal (:error (export-readiness (assoc base :notice "Render error: ELK blew up")))
                    "Render error: ELK blew up")
      (assert/equal (:ready (export-readiness (assoc base :notice "PNG side is read-only"))) true))))

(test "deck-readiness waits for the md page's text or its error"
  (fn []
    (assert/ok (nil? (deck-readiness {:md nil :error nil})))
    (assert/equal (:ready (deck-readiness {:md {:page true :text "# T"} :error nil})) true)
    (assert/equal (:ready (deck-readiness {:md {:page true :text ""} :error nil})) true)
    (assert/equal (:error (deck-readiness {:md nil :error "Doc error: x"})) "Doc error: x")))

(test "side-readiness takes the slide's graph as presenting draws it"
  (fn []
    (let [base {:scene {:items []} :layouting false :collapsed-boxes (js/Set. ["a"]) :error nil}]
      ;; collapsed boxes stay collapsed: the page shows what presenting does
      (assert/equal (:ready (side-readiness base)) true)
      (assert/ok (nil? (side-readiness (assoc base :layouting true))))
      (assert/ok (nil? (side-readiness (assoc base :scene nil))))
      (assert/equal (:error (side-readiness (assoc base :scene nil :error "Graph error: x")))
                    "Graph error: x"))))

(test "print-pages: a page per slide, and per step of a graph with steps"
  (fn []
    (let [one {:kind "graph" :path "a.edn" :states [{:svg "a0" :width 10 :height 20 :label "start"}]}
          stepped {:kind "graph" :path "s.edn" :theme {"bg" "#000"}
                   :states [{:svg "s0" :width 1 :height 2 :label "start"}
                            {:svg "s1" :width 3 :height 4 :label "add a cache"}]}
          pic {:kind "image" :src "p.png"}]
      (assert/deepEqual (print-pages [nil one pic])
                        [{:slide 0 :side nil :step nil}
                         {:slide 1 :side {:kind "graph" :path "a.edn" :svg "a0" :width 10 :height 20} :step nil}
                         {:slide 2 :side pic :step nil}])
      ;; each step is a page of its slide, the side drawn in that state
      (assert/deepEqual (print-pages [stepped nil])
                        [{:slide 0 :side {:kind "graph" :path "s.edn" :theme {"bg" "#000"} :svg "s0" :width 1 :height 2}
                          :step {:count "1 / 2" :label "start"}}
                         {:slide 0 :side {:kind "graph" :path "s.edn" :theme {"bg" "#000"} :svg "s1" :width 3 :height 4}
                          :step {:count "2 / 2" :label "add a cache"}}
                         {:slide 1 :side nil :step nil}]))))

(test "layout-landing: the newest run shows, an overtaken one only caches"
  ;; layouts run off the page's thread, so a reload or a box toggle can
  ;; start a run while another is in flight; runs finish in order
  (fn []
    (let [now {:gen 2 :seq 5 :key "a"}]
      (assert/deepEqual (layout-landing {:gen 2 :seq 5 :key "a"} now)
                        {:cache true :show true :idle true})
      ;; a box toggled meanwhile: keep it for that set, the newer run
      ;; owns the indicator
      (assert/deepEqual (layout-landing {:gen 2 :seq 4 :key "b"} now)
                        {:cache true :show false :idle false})
      ;; started again for the same set: the newer run shows it
      (assert/deepEqual (layout-landing {:gen 2 :seq 4 :key "a"} now)
                        {:cache true :show false :idle false})
      ;; the file changed meanwhile: a stale layout, kept nowhere
      (assert/deepEqual (layout-landing {:gen 1 :seq 4 :key "a"} now)
                        {:cache false :show false :idle false})
      ;; ... and no newer run followed (the page went to an md page):
      ;; nothing shows, but the indicator must not stay
      (assert/deepEqual (layout-landing {:gen 1 :seq 5 :key "a"} now)
                        {:cache false :show false :idle true}))))

(test "md-target resolves the selection's :md-ref against the graph file"
  (fn []
    (assert/deepEqual (md-target "sub/g.edn" {:kind "node" :attrs {:md-ref "docs/a.md"}})
                      {:path "sub/docs/a.md"})
    (assert/deepEqual (md-target "sub/g.edn" {:kind "box" :attrs {:md-ref "../README.MD"}})
                      {:path "README.MD"})
    (assert/ok (some? (:error (md-target "g.edn" {:kind "node" :attrs {:md-ref "../out.md"}}))))
    (assert/ok (some? (:error (md-target "g.edn" {:kind "node" :attrs {:md-ref "notes.txt"}}))))
    (assert/ok (nil? (md-target "g.edn" {:kind "node" :attrs {:md-ref " "}})))
    (assert/ok (nil? (md-target "g.edn" {:kind "node" :attrs {}})))))

(test "from-disk and to-disk round-trip CRLF"
  (fn []
    (assert/equal (from-disk "a\r\nb\r\n") "a\nb\n")
    (assert/equal (to-disk "a\nb\n" true) "a\r\nb\r\n")
    (assert/equal (to-disk "a\nb\n" false) "a\nb\n")))

(def doc-0 {:path "a.md" :full false :saving false})

(test "adopt-doc takes the disk text as clean state"
  (fn []
    (let [md (adopt-doc doc-0 {:text "a\r\nb" :version "v1" :exists true})]
      (assert/equal (:text md) "a\nb")
      (assert/equal (:saved md) "a\nb")
      (assert/equal (:base md) "v1")
      (assert/equal (:crlf md) true)
      (assert/equal (:exists md) true)
      (assert/ok (not (md-dirty? md))))
    (let [md (adopt-doc doc-0 {:text "" :version nil :exists false})]
      (assert/ok (nil? (:base md)))
      (assert/equal (:exists md) false)
      (assert/ok (not (md-dirty? md)) "an untouched new file is not dirty"))))

(test "md-dirty? compares with the last loaded or saved text"
  (fn []
    (let [md (adopt-doc doc-0 {:text "x" :version "v1" :exists true})]
      (assert/ok (not (md-dirty? md)))
      (assert/ok (md-dirty? (assoc md :text "y")))
      ;; a vanished file is not brought back by Close unless you edited it
      (assert/ok (not (md-dirty? (gone-doc md))) "untouched: nothing to save")
      (assert/ok (md-dirty? (gone-doc (assoc md :text "y"))) "edited: still unsaved")
      (assert/equal (:exists (gone-doc md)) false)
      (assert/ok (nil? (:base (gone-doc md))))
      ;; deleted and written again (git checkout): an untouched panel takes it
      (assert/equal (poll-outcome (gone-doc md) {:text "z" :version "v2" :exists true}) "take"))))

(test "poll-outcome decides what a fetched doc means"
  (fn []
    (let [clean (adopt-doc doc-0 {:text "x" :version "v1" :exists true})
          dirty (assoc clean :text "mine")]
      (assert/equal (poll-outcome clean {:text "x" :version "v1" :exists true}) "same")
      (assert/equal (poll-outcome clean {:text "y" :version "v2" :exists true}) "take")
      (assert/equal (poll-outcome dirty {:text "y" :version "v2" :exists true}) "conflict")
      ;; the disk caught up with the local text: no conflict
      (assert/equal (poll-outcome dirty {:text "mine" :version "v3" :exists true}) "take")
      (assert/equal (poll-outcome clean {:text "" :version nil :exists false}) "gone")
      (assert/equal (poll-outcome dirty {:text "" :version nil :exists false}) "gone")
      ;; a new file still missing; base nil vs version nil (also undefined)
      (let [fresh (adopt-doc doc-0 {:text "" :version nil :exists false})]
        (assert/equal (poll-outcome fresh {:text "" :version nil :exists false}) "same")
        (assert/equal (poll-outcome (dissoc fresh :base) {:text "" :exists false}) "same")
        (assert/equal (poll-outcome fresh {:text "z" :version "v9" :exists true}) "take")))))

(test "f m opens the md of a node or box"
  (fn []
    (assert/equal (chord-action "node" ["f" "m"] []) "open-md")
    (assert/equal (chord-action "box" ["f" "m"] []) "open-md")
    (assert/ok (nil? (chord-action "edge" ["f" "m"] [])))
    (assert/equal (chord-for "node" "open-md") "f m")))

(test "save-result applies a save's response to the doc it saved, only"
  (fn []
    (let [md (assoc (adopt-doc doc-0 {:text "a" :version "v1" :exists true}) :text "ab" :saving true)
          ok (save-result md "a.md" "ab" {:version "v2"})]
      (assert/equal (:base ok) "v2")
      (assert/equal (:saved ok) "ab")
      (assert/equal (:saving ok) false)
      (assert/ok (not (md-dirty? ok)))
      ;; typed during the save: what was sent is saved, the rest is not
      (assert/ok (md-dirty? (save-result (assoc md :text "abc") "a.md" "ab" {:version "v2"})))
      (let [c (save-result md "a.md" "ab" {:error "changed on disk" :text "x" :version "v9" :exists true})]
        (assert/equal (:error c) "changed on disk")
        (assert/deepEqual (:conflict c) {:text "x" :version "v9" :exists true})
        (assert/equal (:saving c) false))
      (let [l (save-result md "a.md" "ab" {:error "locked by t"})]
        (assert/equal (:error l) "locked by t")
        (assert/ok (nil? (:conflict l))))
      ;; the panel was closed or switched to another doc meanwhile
      (assert/ok (nil? (save-result nil "a.md" "ab" {:version "v2"})))
      (let [other (assoc md :path "b.md")]
        (assert/equal (save-result other "a.md" "ab" {:version "v2"}) other)))))

(test "parent-box and split-parent place an element next to the selection"
  (fn []
    (let [pof {"n:a" "grp" "n:b" "grp" "n:c" "other" "b:grp" "outer"}]
      (assert/equal (parent-box pof "a") "grp")
      (assert/equal (parent-box pof "grp") "outer")
      (assert/ok (nil? (parent-box pof "top")))
      (assert/equal (split-parent pof ["a" "b"]) "grp")
      ;; ends in different boxes, or one at top level: X goes to top level
      (assert/ok (nil? (split-parent pof ["a" "c"])))
      (assert/ok (nil? (split-parent pof ["a" "top"])))
      (assert/ok (nil? (split-parent pof ["top" "top2"]))))))

(test "creation-ops: boxes, siblings, here-connected and incoming nodes"
  (fn []
    (let [node {:section "nodes" :id "api"}
          box {:section "boxes" :id "grp"}
          nm (fn [section id v] {:op "set-attr" :section section :id id :attr "name" :value (str "\"" v "\"") :fallback false})]
      (assert/deepEqual (creation-ops {:for "box" :text "Zone"} nil)
                        {:ops [{:op "add-box" :id "zone"} (nm "boxes" "zone" "Zone")] :focus "b:zone"})
      (assert/deepEqual (creation-ops {:for "box-inbox" :text "Zone"} box)
                        {:ops [{:op "add-box" :id "zone"} (nm "boxes" "zone" "Zone")
                               {:op "box-add" :box "grp" :member "zone"}]
                         :focus "b:zone"})
      (assert/deepEqual (creation-ops {:for "sibling" :text "DB" :parent "grp"} node)
                        {:ops [{:op "add-node" :id "db"} (nm "nodes" "db" "DB")
                               {:op "box-add" :box "grp" :member "db"}]
                         :focus "n:db"})
      ;; at top level: no box-add (a nil box would fail the whole batch)
      (assert/deepEqual (:ops (creation-ops {:for "sibling" :text "DB" :parent nil} node))
                        [{:op "add-node" :id "db"} (nm "nodes" "db" "DB")])
      (assert/deepEqual (:ops (creation-ops {:for "connect-here" :text "DB" :parent "grp"} node))
                        [{:op "add-node" :id "db"} (nm "nodes" "db" "DB")
                         {:op "add-edge" :from "api" :to "db" :direction "->"}
                         {:op "box-add" :box "grp" :member "db"}])
      (assert/deepEqual (:ops (creation-ops {:for "incoming" :text "DB" :parent nil} node))
                        [{:op "add-node" :id "db"} (nm "nodes" "db" "DB")
                         {:op "add-edge" :from "db" :to "api" :direction "->"}])
      ;; name::type still sets the type, last
      (assert/deepEqual (last (:ops (creation-ops {:for "box" :text "Zone::infra"} nil)))
                        {:op "set-attr" :section "boxes" :id "zone" :attr "type" :value "\"infra\"" :fallback false})
      (assert/ok (nil? (creation-ops {:for "sibling" :text "((("} node))))))

(test "creation-ops: split puts the new node between the edge's ends"
  (fn []
    (let [edge {:section "edges" :id ["a" "b"]}
          nm {:op "set-attr" :section "nodes" :id "x" :attr "name" :value "\"X\"" :fallback false}]
      (assert/deepEqual (creation-ops {:for "split" :text "X" :parent "grp" :direction "->"} edge)
                        {:ops [{:op "add-node" :id "x"} nm
                               {:op "box-add" :box "grp" :member "x"}
                               {:op "retarget-edge" :edge ["a" "b"] :end "target" :to "x"}
                               {:op "add-edge" :from "x" :to "b" :direction "->"}]
                         :focus "n:x"})
      ;; no direction on the original: none on the new half; top level: no box-add
      (assert/deepEqual (:ops (creation-ops {:for "split" :text "X" :parent nil :direction nil} edge))
                        [{:op "add-node" :id "x"} nm
                         {:op "retarget-edge" :edge ["a" "b"] :end "target" :to "x"}
                         {:op "add-edge" :from "x" :to "b"}]))))

(def ^:private all (fn [_] true))
(def ^:private two-pairs [{:file "a.edn" :id "x"} {:file "b.edn" :id "y"}])

(test "chord-action resolves complete chords of any length"
  (fn []
    (assert/equal (chord-action "node" ["d" "d"] []) "delete")
    (assert/deepEqual (chord-action "edge" ["e" "3"] []) ["direction" "<->"])
    (assert/deepEqual (chord-action "edge" ["c" "t"] []) ["retarget" "target"])
    (assert/equal (chord-action "node" ["a" "b"] []) "add-to-box")
    (assert/equal (chord-action "box" ["a" "b"] []) "add-box-member")
    (assert/equal (chord-action "box" ["a" "n"] []) "add-node-member")
    (assert/equal (chord-action nil ["n" "n" "n"] []) "new-node")
    (assert/equal (chord-action "node" ["n" "n" "n"] []) "new-connected-node")
    (assert/equal (chord-action "box" ["n" "n" "n"] []) "new-node-in-box")
    (assert/equal (chord-action nil ["n" "n" "b"] []) "new-free-box")
    (assert/equal (chord-action "box" ["n" "n" "b"] []) "new-box-in-box")
    (assert/equal (chord-action "node" ["n" "n" "s"] []) "new-sibling")
    (assert/equal (chord-action "box" ["n" "n" "c"] []) "new-connected-here")
    (assert/equal (chord-action "node" ["n" "n" "i"] []) "new-incoming")
    (assert/equal (chord-action "edge" ["n" "n" "e"] []) "split-edge")
    (assert/equal (chord-action "node" ["n" "b"] []) "new-box")
    (assert/equal (chord-action "box" ["r" "r"] []) "rename")
    (assert/equal (chord-action "box" ["r" "n"] []) "remove-node-member")
    (assert/equal (chord-action "node" ["r" "b"] []) "remove-from-box")
    (assert/equal (chord-action "edge" ["f" "r"] []) "follow-ref")
    (assert/equal (chord-action "node" ["f" "m"] []) "open-md")
    ;; c b / c n change a node into a box and back (#246)
    (assert/equal (chord-action "node" ["c" "b"] []) "to-box")
    (assert/equal (chord-action "box" ["c" "n"] []) "to-node")
    ;; n n is a group now, and kinds still matter
    (assert/ok (nil? (chord-action "box" ["n" "n"] [])))
    (assert/ok (nil? (chord-action "node" ["c" "n"] [])))
    (assert/ok (nil? (chord-action "box" ["c" "b"] [])))
    (assert/ok (nil? (chord-action "edge" ["c" "b"] [])))
    (assert/ok (nil? (chord-action "node" ["n" "n" "b"] [])))
    (assert/ok (nil? (chord-action "edge" ["a" "e"] [])))
    (assert/ok (nil? (chord-action nil ["d" "d"] [])))
    (assert/ok (nil? (chord-action "node" ["z" "z"] [])))))

(test "f p follows the one pair, or numbers several"
  (fn []
    (assert/equal (chord-action "node" ["f" "p"] [{:file "a.edn" :id "x"}]) "follow-pair")
    (assert/ok (nil? (chord-action "edge" ["f" "p"] [{:file "a.edn" :id "x"}])))
    (assert/ok (nil? (chord-action "box" ["f" "p"] two-pairs)))
    (assert/ok (chord-prefix? "box" ["f" "p"] all two-pairs))
    (assert/deepEqual (chord-action "box" ["f" "p" "2"] two-pairs) ["follow-pair" 1])
    (assert/ok (nil? (chord-action "box" ["f" "p" "3"] two-pairs)))))

(test "chord-prefix? knows the groups for the selection"
  (fn []
    (assert/ok (chord-prefix? nil ["n"] all []))
    (assert/ok (chord-prefix? nil ["n" "n"] all []))
    (assert/ok (chord-prefix? "edge" ["n"] all []))
    (assert/ok (not (chord-prefix? nil ["d"] all [])))
    (assert/ok (not (chord-prefix? "node" ["n" "n" "n"] all [])))
    (assert/ok (not (chord-prefix? "node" ["f" "p"] all [{:file "a.edn" :id "x"}])))
    (assert/ok (not (chord-prefix? "node" ["z"] all [])))))

(test "chord-prefix? is false for a group with nothing available under it"
  (fn []
    ;; a node without :ref, pair or :md-ref: f would open an empty pop-out
    (let [no-follow (fn [a] (not (contains? #{"follow-ref" "follow-pair" "open-md"} a)))]
      (assert/ok (not (chord-prefix? "node" ["f"] no-follow [])))
      (assert/ok (chord-prefix? "node" ["n"] no-follow [])))))

(test "chord-for finds the chord behind an action, for the button hints"
  (fn []
    (assert/equal (chord-for "node" "delete") "d d")
    (assert/equal (chord-for "edge" ["direction" "<-"]) "e 2")
    (assert/equal (chord-for nil "new-free-box") "n n b")
    (assert/equal (chord-for "box" "new-node-in-box") "n n n")
    (assert/equal (chord-for "node" "new-box") "n b")
    (assert/equal (chord-for "node" "to-box") "c b")
    (assert/equal (chord-for "box" "to-node") "c n")
    (assert/ok (nil? (chord-for "edge" "add-to-box")))))

(test "chord-menu lists what comes next, collapsing chains and single chords"
  (fn []
    ;; nothing selected: n → n n is a chain, so it shows both chords
    (assert/deepEqual (chord-menu nil [] (fn [a] (contains? #{"new-node" "new-free-box"} a)) [])
                      [{:keys ["n" "n" "n"] :label "new node" :action "new-node"}
                       {:keys ["n" "n" "b"] :label "new box" :action "new-free-box"}])
    (assert/deepEqual (chord-menu nil [] all [])
                      [{:keys ["n"] :label "new" :group true}
                       {:keys ["s"] :label "select" :group true}
                       {:keys ["p" "p"] :label "paste" :action "paste"}])
    (assert/deepEqual (mapv :keys (chord-menu "select" [] all []))
                      [["s"] ["y" "y"] ["x" "x"] ["d" "d"]])
    (assert/deepEqual (chord-menu nil ["n"] all [])
                      [{:keys ["n" "n"] :label "new node" :action "new-node"}
                       {:keys ["n" "b"] :label "new box" :action "new-free-box"}])
    ;; a node: n holds a group and a chord
    (assert/deepEqual (chord-menu "node" ["n"] all [])
                      [{:keys ["n"] :label "new element" :group true}
                       {:keys ["b"] :label "wrap in box" :action "new-box"}])
    (assert/deepEqual (mapv :action (chord-menu "node" ["n" "n"] all []))
                      ["new-connected-node" "new-sibling" "new-connected-here" "new-incoming"])
    ;; root for a node, with only some actions available: a group with one
    ;; available chord shows the chord itself; empty groups vanish
    (let [avail (fn [a] (contains? #{"add-edge" "add-to-box" "rename" "delete"
                                     "new-connected-node" "new-sibling" "new-box"} a))]
      (assert/deepEqual (chord-menu "node" [] avail [])
                        [{:keys ["a"] :label "add" :group true}
                         {:keys ["n"] :label "new" :group true}
                         {:keys ["r" "r"] :label "rename" :action "rename"}
                         {:keys ["d" "d"] :label "delete" :action "delete"}]))))

(test "chord-menu numbers pairs, nine at most"
  (fn []
    (assert/deepEqual (chord-menu "box" ["f" "p"] all two-pairs)
                      [{:keys ["1"] :label "a.edn#x" :action ["follow-pair" 0]}
                       {:keys ["2"] :label "b.edn#y" :action ["follow-pair" 1]}])
    (let [many (mapv (fn [i] {:file "v.edn" :id (str "e" i)}) (range 12))]
      (assert/equal (count (chord-menu "box" ["f" "p"] all many)) 9)
      (assert/ok (nil? (chord-action "box" ["f" "p" "0"] many))))))

(test "doc-kind: .md in any case is an md page, a video a video, everything else a graph"
  (fn []
    (assert/equal (doc-kind "notes.md") "md")
    (assert/equal (doc-kind "a/B.MD") "md")
    (assert/equal (doc-kind "g.edn") "graph")
    (assert/equal (doc-kind "x.png") "graph")
    (assert/equal (doc-kind "a/Clip.MP4") "video")
    (assert/equal (doc-kind "a/clip.webm") "video")
    (assert/equal (doc-kind nil) "graph")))

(test "link-target resolves against the md file holding the link"
  (fn []
    (assert/deepEqual (link-target "docs/notes.md" "../pay.edn") {:path "pay.edn" :kind "graph"})
    (assert/deepEqual (link-target "docs/notes.md" "sub/a.MD") {:path "docs/sub/a.MD" :kind "md"})
    (assert/deepEqual (link-target "notes.md" "x.png") {:path "x.png" :kind "graph"})
    (assert/deepEqual (link-target "notes.md" "../out.md")
                      {:error "link \"../out.md\" leaves the served folder"})))

(test "downstream-graph?: an .edn in the md file's folder or below"
  (fn []
    (assert/equal (downstream-graph? "docs/notes.md" "docs/a.edn") true)
    (assert/equal (downstream-graph? "docs/notes.md" "docs/sub/b.EDN") true)
    (assert/equal (downstream-graph? "notes.md" "deep/er/c.edn") true)
    (assert/equal (downstream-graph? "docs/notes.md" "pay.edn") false)
    (assert/equal (downstream-graph? "docs/notes.md" "docsx/a.edn") false)
    (assert/equal (downstream-graph? "docs/notes.md" "docs/x.png") false)
    (assert/equal (downstream-graph? "docs/notes.md" nil) false)))

(test "match-choices keeps the paths holding every word, any case"
  (fn []
    (let [fs ["a.edn" "docs/Pay.edn" "lib/tpl/pay-flow.edn"]]
      (assert/deepEqual (match-choices fs "") fs)
      (assert/deepEqual (match-choices fs "  ") fs)
      (assert/deepEqual (match-choices fs "pay") ["docs/Pay.edn" "lib/tpl/pay-flow.edn"])
      (assert/deepEqual (match-choices fs "tpl PAY") ["lib/tpl/pay-flow.edn"])
      (assert/deepEqual (match-choices fs "zzz") []))))

(test "line-markers: one marker per line with followable links"
  (fn []
    (let [a {:line 1 :label "a" :dest "a.md" :kind "inline"}
          b {:line 1 :label "b" :dest "b.edn" :kind "inline"}
          web {:line 2 :label "w" :dest "http://x.md" :kind "inline"}
          ref-use {:line 3 :label "u" :dest "c.svg" :kind "ref"}
          ref-def {:line 5 :label "u" :dest "c.svg" :kind "def"}]
      (assert/deepEqual (line-markers [a b web ref-use ref-def])
                        [{:line 1 :links [a b]} {:line 3 :links [ref-use]} {:line 5 :links [ref-def]}])
      (assert/deepEqual (line-markers []) []))))

(test "the side graph rides along in the URL, other parameters kept"
  (fn []
    (assert/deepEqual (parse-nav "?side=sub%2Fpay.edn") {:file nil :trail [] :side "sub/pay.edn"})
    (assert/deepEqual (parse-nav "?side=") {:file nil :trail []})
    (assert/equal (with-side "" "pay.edn") "?side=pay.edn")
    (assert/deepEqual (parse-nav (with-side (nav-query "docs/n.md" [{:path "r.edn"}]) "docs/a b.edn"))
                      {:file "docs/n.md" :trail [{:path "r.edn"}] :side "docs/a b.edn"})
    (assert/equal (with-side "?file=n.md&side=a.edn" nil) "?file=n.md")
    (assert/equal (with-side "?side=a.edn" nil) "")))

(test "mark-open? when one of the line's links leads to the side graph"
  (fn []
    (let [m {:line 3 :links [{:dest "a.md"} {:dest "../pay.edn"}]}]
      (assert/equal (mark-open? "docs/n.md" m "pay.edn") true)
      (assert/equal (mark-open? "docs/n.md" m "docs/pay.edn") false)
      (assert/equal (mark-open? "docs/n.md" m nil) false)
      (assert/equal (mark-open? "n.md" {:line 1 :links [{:dest "../x.edn"}]} "x.edn") false))))

(test "link-title names label and target, and a refused one says why"
  (fn []
    (assert/equal (link-title "notes.md" {:label "the graph" :dest "pay.edn"}) "the graph → pay.edn")
    (assert/equal (link-title "notes.md" {:label "x" :dest "../o.md"}) "x → ../o.md — leaves the served folder")))

(test "slide: the presentation's slide number, 1-based, in the query string"
  (fn []
    (assert/deepEqual (parse-nav "?file=d.md&slide=3") {:file "d.md" :trail [] :slide 3})
    (assert/deepEqual (parse-nav "?file=d.md&slide=0") {:file "d.md" :trail []})
    (assert/deepEqual (parse-nav "?file=d.md&slide=x") {:file "d.md" :trail []})
    (assert/equal (with-slide "?file=d.md" 2) "?file=d.md&slide=2")
    (assert/equal (with-slide "?file=d.md&slide=2&side=g.edn" nil) "?file=d.md&side=g.edn")
    (assert/equal (with-slide "?slide=2" nil) "")))

(test "parse-nav and nav-query carry the compare of the graph shown and of each trail entry"
  (fn []
    (assert/deepEqual (parse-nav "?file=api.edn&compare=next") {:file "api.edn" :trail [] :compare "next"})
    (assert/deepEqual (parse-nav "?file=api.edn&compare=") {:file "api.edn" :trail []})
    (let [trail [{:path "n,1.md"} {:path "a:b.edn" :compare "v2"} {:path "api.edn" :compare "next"}]
          q (nav-query "db.edn" trail nil "next")]
      (assert/deepEqual (parse-nav q) {:file "db.edn" :trail trail :compare "next"}))
    ;; no compare anywhere: the URL is as before
    (assert/equal (nav-query "db.edn" [{:path "a.edn"}]) "?file=db.edn&trail=a.edn")
    (assert/deepEqual (parse-nav "?trail=a%253Ab.edn") {:file nil :trail [{:path "a:b.edn"}]})
    ;; an empty compare, as in a hand-made URL, is none
    (assert/deepEqual (parse-nav "?trail=a.edn%3A") {:file nil :trail [{:path "a.edn"}]})))

(test "follow-url and crumb-url keep each entry's compare"
  (fn []
    ;; md page with a compared side graph → follow a ref from it
    (let [q (follow-url "api.edn" [{:path "notes.md"}] "db.edn" nil {:from "next" :to "next"})]
      (assert/deepEqual (parse-nav q) {:file "db.edn" :trail [{:path "notes.md"} {:path "api.edn" :compare "next"}]
                                       :compare "next"})
      (let [nav (parse-nav q)]
        ;; back to the graph: it is compared again
        (assert/deepEqual (parse-nav (crumb-url (:trail nav) 1 "db.edn" {:compare "next"}))
                          {:file "api.edn" :trail [{:path "notes.md"}] :compare "next"})
        ;; back to the md page: the graph after it shows beside it, compared
        (assert/deepEqual (parse-nav (crumb-url (:trail nav) 0 "db.edn" {:compare "next"}))
                          {:file "notes.md" :trail [] :side "api.edn" :compare "next"})))
    ;; the md page itself was last: its side takes the current compare
    (assert/deepEqual (parse-nav (crumb-url [{:path "notes.md"}] 0 "api.edn" {:compare "v2"}))
                      {:file "notes.md" :trail [] :side "api.edn" :compare "v2"})
    (assert/deepEqual (parse-nav (follow-url "a.edn" [] "b.edn")) {:file "b.edn" :trail [{:path "a.edn"}]})))

(test "with-compare sets or drops the compare parameter"
  (fn []
    (assert/equal (with-compare "?file=n.md&side=a.edn" "next") "?file=n.md&side=a.edn&compare=next")
    (assert/equal (with-compare "?file=n.md&side=a.edn&compare=next" nil) "?file=n.md&side=a.edn")))

(test "follow-compare: a link says its own, a ref or pair keeps the current, an md file has none"
  (fn []
    (assert/equal (follow-compare "api.edn" "next" nil) "next")
    (assert/equal (follow-compare "api.edn" nil "next") "next")
    (assert/equal (follow-compare "api.edn" "v2" "next") "v2")
    (assert/equal (follow-compare "notes.md" "next" "next") nil)
    (assert/equal (follow-compare "api.edn" nil nil) nil)))

(test "create-body carries a compare"
  (fn []
    (assert/deepEqual (create-body "new" "a.edn" "next") {:file "new" :path "a.edn" :compare "next"})
    (assert/deepEqual (create-body "new" "a.edn" nil) {:file "new" :path "a.edn"})))

(test "mark-open? and link-title know a link's compare"
  (fn []
    (let [m {:links [{:label "a" :dest "pay.edn" :compare "next"}]}]
      (assert/equal (mark-open? "n.md" m "pay.edn" "next") true)
      (assert/equal (mark-open? "n.md" m "pay.edn" nil) false)
      (assert/equal (mark-open? "n.md" {:links [{:label "a" :dest "pay.edn"}]} "pay.edn" nil) true)
      (assert/equal (link-title "n.md" (first (:links m))) "a → pay.edn?compare=next")
      (assert/equal (link-title "n.md" {:label "a" :dest "pay.edn" :compare "next" :element "web,api"})
                    "a → pay.edn?compare=next#web,api"))))

(test "select mode: s s / s a / s r enter it, y y x x d d act on it, p p pastes outside it"
  (fn []
    (assert/equal (chord-action nil ["s" "s"] []) "select-mode")
    (assert/equal (chord-action "node" ["s" "s"] []) "select-mode")
    (assert/equal (chord-action "edge" ["s" "a"] []) "select-all")
    (assert/equal (chord-action "box" ["s" "r"] []) "select-rect")
    (assert/equal (chord-action "select" ["s" "a"] []) "select-all")
    (assert/equal (chord-action "select" ["s" "r"] []) "select-rect")
    (assert/equal (chord-action "select" ["y" "y"] []) "copy")
    (assert/equal (chord-action "select" ["x" "x"] []) "cut")
    (assert/equal (chord-action "select" ["d" "d"] []) "delete-selected")
    (assert/equal (chord-action nil ["p" "p"] []) "paste")
    (assert/equal (chord-action "box" ["p" "p"] []) "paste")
    (assert/ok (nil? (chord-action "select" ["p" "p"] [])))
    (assert/ok (nil? (chord-action "node" ["y" "y"] [])))
    (assert/ok (nil? (chord-action "select" ["n" "n" "n"] [])))
    (assert/equal (chord-for "select" "copy") "y y")))

(test "selection-targets turns scene ids into op targets"
  (fn []
    (assert/deepEqual (selection-targets ["n:a" "b:grp"])
                      [{:section "nodes" :id "a"} {:section "boxes" :id "grp"}])))

(test "paste-op goes into the selected box, else the top level"
  (fn []
    (assert/deepEqual (paste-op "{:nodes {:a nil}}" {:kind "box" :elk-id "b:grp"})
                      {:op "paste" :edn "{:nodes {:a nil}}" :into "grp"})
    (assert/deepEqual (paste-op "{}" {:kind "node" :elk-id "n:a"}) {:op "paste" :edn "{}"})
    (assert/deepEqual (paste-op "{}" nil) {:op "paste" :edn "{}"})))

(test "delete-selection-op names the selection's targets"
  (fn []
    (assert/deepEqual (delete-selection-op ["n:a" "b:grp"])
                      {:op "delete-selection" :ids [{:section "nodes" :id "a"} {:section "boxes" :id "grp"}]})))

(test "step-view reads a link's ?step= against the graph's step names"
  (fn []
    (let [names ["cache" "2" "shard" "cache"]]
      ;; no step: the file as written
      (assert/deepEqual (step-view names nil nil) {:step 0 :compare nil})
      (assert/deepEqual (step-view names "3" nil) {:step 3 :compare nil})
      (assert/deepEqual (step-view names "start" nil) {:step 0 :compare nil})
      (assert/deepEqual (step-view names "shard" nil) {:step 3 :compare nil})
      ;; a number is the step's number, even when a step is named like one
      (assert/deepEqual (step-view names "2" nil) {:step 2 :compare nil})
      ;; two steps of one name: the first
      (assert/deepEqual (step-view names "cache" nil) {:step 1 :compare nil})
      ;; a..b compares step a (old) with step b (shown)
      (assert/deepEqual (step-view names "1..3" nil) {:step 3 :compare 1})
      (assert/deepEqual (step-view names "start..shard" nil) {:step 3 :compare 0})
      (assert/deepEqual (step-view names " 1 .. 4 " nil) {:step 4 :compare 1}))))

(test "step-view says why a ?step= can't show"
  (fn []
    (let [names ["cache"]]
      (assert/equal (:error (step-view names "5" nil)) "?step=5 — no step 5, the last is 1")
      (assert/equal (:error (step-view names "nope" nil)) "?step=nope — no step named \"nope\"")
      (assert/equal (:error (step-view names "1..nope" nil)) "?step=1..nope — no step named \"nope\"")
      (assert/equal (:error (step-view names "1..1" nil)) "?step=1..1 — compares a step with itself")
      (assert/equal (:error (step-view [] "1" nil)) "?step=1 — the graph has no steps")
      ;; a fork comparison shows two files, not the steps of one
      (assert/equal (:error (step-view names "1" "next")) "?step=1 — not with ?compare=, a comparison with a fork has no steps")
      (assert/deepEqual (step-view names nil "next") {:step 0 :compare nil}))))
