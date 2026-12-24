(ns server-test
  (:require [clojure.test :refer [deftest is]]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.cli]
            [babashka.fs]
            [babashka.http-client.websocket]
            [org.httpkit.server]
            [log]
            [proc-util]
            [serve]
            [steps]))

(defn- serve!
  "Point the server at `path` (single-file, or compare against its
  `suffix` fork) the way -main does, with a fresh undo stack."
  ([path] (serve! path nil))
  ([path suffix]
   (reset! serve/files {:root path :suffix suffix})
   (reset! serve/root-dir (.getParentFile (.getCanonicalFile (java.io.File. path))))
   (reset! serve/undo-stacks {})
   (reset! serve/locks {})))

(deftest graph-json-serves-normalized-graph
  (let [out (json/parse-string
             (serve/graph-json
              (str "{:nodes {\"a\" {:name \"A\" :role [:active :passive]}}"
                   " :edges [{:nodes [\"a\" \"a\"] :direction :<-> :name \"self\"}]"
                   " :boxes [{:name \"g\" :components #{\"a\"}}]}")))]
    (is (= "a" (get-in out ["edges" 0 "source"])))
    (is (= true (get-in out ["edges" 0 "arrows" "source"])))
    (is (= ["active" "passive"] (get-in out ["nodes" "a" "attrs" "role"])))
    (is (= ["n:a"] (get-in out ["boxes" 0 "components"])))
    (is (= "g" (get-in out ["parent-of" "n:a"])))
    (is (= [] (get out "warnings")))))

(deftest parse-error-becomes-error-json
  (let [out (json/parse-string (serve/graph-json "{:unclosed"))]
    (is (contains? out "error"))
    (is (string? (get out "error")))))

(deftest parse-args-uses-default-port
  (is (= {:file "g.edn" :suffix nil :port 7373 :debug false} (serve/parse-args ["g.edn"]))))

(deftest parse-args-accepts-port-flag-and-alias
  (is (= {:file "g.edn" :suffix nil :port 9000 :debug false} (serve/parse-args ["g.edn" "--port" "9000"])))
  (is (= {:file "g.edn" :suffix nil :port 9000 :debug false} (serve/parse-args ["g.edn" "-p" "9000"])))
  (is (= {:file "g.edn" :suffix nil :port 9000 :debug false} (serve/parse-args ["--port" "9000" "g.edn"]))))

(deftest parse-args-rejects-bad-input
  (is (contains? (serve/parse-args []) :error))
  (is (contains? (serve/parse-args ["g.edn" "--port" "abc"]) :error))
  (is (contains? (serve/parse-args ["g.edn" "--port" "0"]) :error))
  (is (contains? (serve/parse-args ["g.edn" "--port" "70000"]) :error)))

(deftest parse-args-suffix-enables-compare
  (is (= {:file "a.edn" :suffix "next" :port 7373 :debug false}
         (serve/parse-args ["a.edn" "next"])))
  (is (= {:file "a.edn" :suffix "v2" :port 9000 :debug false}
         (serve/parse-args ["a.edn" "v2" "--port" "9000"])))
  (is (= {:file "a.edn" :suffix nil :port 7373 :debug false}
         (serve/parse-args ["a.edn"]))))

(deftest parse-args-rejects-bad-suffixes
  (is (clojure.string/includes? (:error (serve/parse-args ["a.edn" "ne/xt"])) "invalid suffix: ne/xt"))
  (is (clojure.string/includes? (:error (serve/parse-args ["a.edn" "b.edn"])) "two-file compare was replaced"))
  (is (clojure.string/includes? (:error (serve/parse-args ["a.edn" "b.PNG"])) "two-file compare was replaced"))
  (is (clojure.string/includes? (:error (serve/parse-args ["a.edn" "b.svg"])) "two-file compare was replaced")))

(deftest parse-args-rejects-extra-positionals
  (is (contains? (serve/parse-args ["a.edn" "next" "extra"]) :error)))

(deftest fork-name-puts-the-suffix-before-the-extension
  (is (= "demo-next.edn" (serve/fork-name "demo.edn" "next")))
  (is (= "api/internals-next.edn" (serve/fork-name "api/internals.edn" "next")))
  (is (= "examples/x-v2.png" (serve/fork-name "examples/x.png" "v2")))
  (is (= "a.b/noext-next" (serve/fork-name "a.b/noext" "next"))))

(deftest compare-json-diffs-two-graphs
  (let [out (json/parse-string
             (serve/compare-json "{:nodes {:a {}}}"
                                 "{:nodes {:a {} :b {}}}"
                                 "old.edn" "new.edn"))]
    (is (= "added" (get-in out ["nodes" "b" "diff"])))
    (is (nil? (get-in out ["nodes" "a" "diff"])))
    (is (= {"old" "old.edn" "new" "new.edn"} (get out "compare")))))

(def ^:private early-close
  "The root map closed too early: the edges sit after it (#92)."
  "{:nodes {:a {} :b {}}}\n :edges {[:a :b] {}}}")

(deftest parse-graph-rejects-content-after-the-root-map
  ;; the line is where the map closes: that's where an extra } sits
  (is (thrown-with-msg? Exception
                        #"^content after the end of the graph: its map closes at line 1 — check there for an extra \}$"
                        (serve/parse-graph early-close)))
  (is (thrown-with-msg? Exception #"closes at line 1 " (serve/parse-graph "{:nodes {:a {}}}}")))
  (is (thrown-with-msg? Exception #"closes at line 2 "
                        (serve/parse-graph "{:nodes\r\n {:a {}}}\r\n; the rest\r\n}\r\n")))
  (is (thrown-with-msg? Exception #"closes at line 1 "
                        (serve/parse-graph "{:nodes {}}\n#_ {:x 1}\n:edges {}"))))

(deftest parse-graph-allows-whitespace-comments-and-discards-after-the-root
  (is (= ["a"] (keys (:nodes (serve/parse-graph "{:nodes {:a {}}}\n; note\n#_ {:b {}},\n\n")))))
  ;; as edn/read-string had it: an empty file is an empty graph
  (is (= [] (:warnings (serve/parse-graph ""))))
  (is (= [] (:warnings (serve/parse-graph " \n; nothing yet\n")))))

(deftest parse-graph-leaves-a-non-map-root-to-normalize
  ;; a root that isn't a map gets normalize's warning, not an "extra }" hint
  (let [g (serve/parse-graph ":graph {:nodes {:a {}}}")]
    (is (some #(str/includes? % "root must be a map") (:warnings g)))))

(deftest graph-json-reports-content-after-the-root-as-an-error
  (let [out (json/parse-string (serve/graph-json early-close))]
    (is (str/starts-with? (get out "error") "content after the end of the graph"))
    (is (not (contains? out "nodes")))))

(deftest compare-json-content-after-the-root-names-the-file
  (let [out (json/parse-string (serve/compare-json "{}" early-close "old.edn" "new.edn"))]
    (is (str/starts-with? (get out "error") "new.edn: content after the end of the graph"))))

(deftest start-opens-no-run-log-when-the-port-is-taken
  ;; the CLI retries another port on a BindException; each failed try
  ;; used to leave an empty debug log behind (#98)
  (let [dir (babashka.fs/create-temp-dir {:prefix "serve-test-logs"})
        f (babashka.fs/file (babashka.fs/create-temp-file {:prefix "serve-test" :suffix ".edn"}))]
    (try
      (spit f "{:nodes {:a {}}}")
      (with-open [taken (java.net.ServerSocket. 0 0 (java.net.InetAddress/getByName "127.0.0.1"))]
        (with-redefs [log/default-dir (constantly (str dir))]
          (is (thrown? java.net.BindException
                       (serve/start! {:file (str f) :port (.getLocalPort taken) :debug true})))))
      (is (empty? (babashka.fs/list-dir dir)) "no log file")
      (finally
        (log/clear!)
        (babashka.fs/delete-tree dir)
        (babashka.fs/delete f)))))

(deftest compare-json-parse-error-names-the-file
  (let [out (json/parse-string
             (serve/compare-json "{:unclosed" "{}" "old.edn" "new.edn"))]
    (is (clojure.string/starts-with? (get out "error") "old.edn: ")))
  (let [out (json/parse-string
             (serve/compare-json "{}" "{:unclosed" "old.edn" "new.edn"))]
    (is (clojure.string/starts-with? (get out "error") "new.edn: "))))

(deftest single-file-json-has-no-compare-keys
  (let [out (json/parse-string (serve/graph-json "{:nodes {:a {}}}"))]
    (is (not (contains? out "compare")))
    (is (not (contains? (get-in out ["nodes" "a"]) "diff")))))

(deftest graph-json-includes-file-basename
  (let [out (json/parse-string (serve/graph-json "{:nodes {:a {}}}" "demo.edn"))]
    (is (= "demo.edn" (get out "file"))))
  ;; 1-arity unchanged: no :file key
  (let [out (json/parse-string (serve/graph-json "{:nodes {:a {}}}"))]
    (is (not (contains? out "file")))))

(deftest compare-json-includes-new-file-basename
  (let [out (json/parse-string
             (serve/compare-json "{}" "{}" "examples/old.edn" "examples/new.edn"))]
    (is (= "new.edn" (get out "file")))))

(deftest api-source-serves-raw-text
  (serve! "examples/demo.edn")
  (let [resp (serve/handler {:uri "/api/source"})]
    (is (= 200 (:status resp)))
    (is (= (slurp "examples/demo.edn") (:body resp)))
    (is (clojure.string/starts-with?
         (get-in resp [:headers "Content-Type"]) "text/plain"))))

(deftest api-source-compare-selects-files
  (serve! "examples/demo.edn" "next")
  (is (= (slurp "examples/demo.edn")
         (:body (serve/handler {:uri "/api/source" :query-string "which=old"}))))
  (is (= (slurp "examples/demo-next.edn")
         (:body (serve/handler {:uri "/api/source" :query-string "which=new"}))))
  (is (= (slurp "examples/demo-next.edn")
         (:body (serve/handler {:uri "/api/source"})))))

;; --- Serving PNGs with embedded EDN (issue #46) ----------------------
;;
;; A compare-export PNG fixture is built byte-by-byte here (signature +
;; IHDR-less iTXt chunks are enough for the extractor, which walks
;; chunks without decoding the image or checking CRCs).

(defn- be32* [n]
  [(bit-and (bit-shift-right n 24) 0xff)
   (bit-and (bit-shift-right n 16) 0xff)
   (bit-and (bit-shift-right n 8) 0xff)
   (bit-and n 0xff)])

(defn- itxt* [kw text]
  (let [kw-b (map int kw)
        txt-b (seq (.getBytes text "UTF-8"))
        data (concat kw-b [0 0 0 0 0] txt-b)]
    (concat (be32* (count data)) (map int "iTXt") data [0 0 0 0])))

(defn- edit-req
  "A POST /api/edit request map. Defaults to a same-origin-shaped request
  (JSON content-type, port matching serve/default-port) so existing tests
  that don't care about the Task-13 Origin/Content-Type guard keep
  passing; :headers here are merged over those defaults so a test can
  override just what it needs (e.g. a foreign :origin, or a nil
  \"content-type\" to simulate a missing header)."
  ([body] (edit-req body nil))
  ([body {:keys [headers server-port]}]
   {:uri "/api/edit" :request-method :post
    :headers (merge {"content-type" "application/json"} headers)
    :server-port (or server-port serve/default-port)
    :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))}))

(defn- temp-edn [text]
  (let [f (java.io.File/createTempFile "edit-test" ".edn")]
    (.deleteOnExit f) (spit f text) (.getPath f)))

(defn- png-bytes* [chunks]
  (byte-array (map unchecked-byte (concat [137 80 78 71 13 10 26 10] (apply concat chunks)))))

(defn- temp-png* [chunks]
  (let [f (java.io.File/createTempFile "serve-test" ".png")]
    (.deleteOnExit f)
    (with-open [os (clojure.java.io/output-stream f)] (.write os (png-bytes* chunks)))
    (.getPath f)))

(defn- temp-dir* []
  (.toFile (java.nio.file.Files/createTempDirectory "serve-test" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- with-temp-dir*
  "Call (f dir) with a fresh temp dir (java.io.File), deleting the tree
  afterwards regardless of outcome."
  [f]
  (let [dir (temp-dir*)]
    (try (f dir)
         (finally (babashka.fs/delete-tree (.toPath dir))))))

(defn- write! [dir rel content]
  (let [f (java.io.File. dir rel)]
    (.mkdirs (.getParentFile f))
    (if (bytes? content)
      (with-open [os (clojure.java.io/output-stream f)] (.write os content))
      (spit f content))
    (.getPath f)))

(deftest api-graph-suffix-compare-accepts-png-sides
  (with-temp-dir*
    (fn [dir]
      (let [p (write! dir "x.png" (png-bytes* [(itxt* "simpleviz-edn-new" "{:nodes {:a {}}}")]))]
        (write! dir "x-next.png" (png-bytes* [(itxt* "simpleviz-edn" "{:nodes {:a {} :b {}}}")]))
        (serve! p "next")
        (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
          (is (contains? out "compare"))
          (is (= "added" (get-in out ["nodes" "b" "diff"])))
          (is (false? (get out "editable")))
          (is (false? (get out "editable-old"))))))))

(deftest api-graph-compare-mode-carries-editable-flags
  (with-temp-dir*
    (fn [dir]
      (let [p (write! dir "g.edn" "{:nodes {:a nil}}")]
        (write! dir "g-next.edn" "{:nodes {:a nil :b nil}}")
        (serve! p "next")
        (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
          (is (true? (get out "editable")))
          (is (true? (get out "editable-old")))
          (is (= "g.edn" (get out "path")))
          (is (= {"old" "g.edn" "new" "g-next.edn"} (get out "compare"))))))))

(deftest api-edit-refuses-png-in-old-slot
  (with-temp-dir*
    (fn [dir]
      (let [p (write! dir "x.png" (png-bytes* [(itxt* "simpleviz-edn" "{:nodes {:a {}}}")]))]
        (write! dir "x-next.png" (png-bytes* [(itxt* "simpleviz-edn" "{:nodes {:a {}}}")]))
        (serve! p "next")
        (is (= "PNG and SVG sources are read-only"
               (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :ops []})))) "error")))))))

(deftest api-graph-file-param-refused-in-embedded-compare
  (let [f (temp-png* [(itxt* "simpleviz-edn-old" "{:nodes {:a {}}}")
                      (itxt* "simpleviz-edn-new" "{:nodes {:a {} :b {}}}")])]
    (serve! f)
    (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=x.edn"})))]
      (is (= "refs are not available in an embedded compare" (get out "error"))))
    (is (= 0 (get (json/parse-string (:body (serve/handler {:uri "/api/version" :query-string "file=x.edn"}))) "mtime")))
    (is (= 404 (:status (serve/handler {:uri "/api/source" :query-string "file=x.edn"}))))
    (is (= "refs are not available in an embedded compare"
           (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "x.edn" :ops []})))) "error")))))

(deftest api-source-old-without-compare-404s
  (serve! "examples/demo.edn")
  (is (= 404 (:status (serve/handler {:uri "/api/source" :query-string "which=old"})))))

(deftest api-source-deleted-file-404s-instead-of-500
  ;; A file that vanished between serve-startup and the request (e.g.
  ;; deleted mid-serve) must not slurp-throw a raw exception message
  ;; (incl. the absolute path) back to the client as a 500.
  (serve! "test/fixtures/does-not-exist.edn")
  (let [resp (serve/handler {:uri "/api/source"})]
    (is (= 404 (:status resp)))
    (is (= "not found" (:body resp)))))

(deftest api-source-which-regex-is-anchored
  ;; A substring match like "awhich=old" must not be treated as
  ;; which=old — it should fall through to the default (single-file
  ;; mode: :new, unaffected by :old since it's nil here).
  (serve! "examples/demo.edn")
  (let [resp (serve/handler {:uri "/api/source" :query-string "awhich=old"})]
    (is (= 200 (:status resp)))
    (is (= (slurp "examples/demo.edn") (:body resp)))))

(deftest api-graph-serves-png-embedded-edn
  (serve! "test/fixtures/embedded.png")
  (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
    (is (contains? (get out "nodes") "a"))
    (is (= "embedded.png" (get out "file")))
    (is (not (contains? out "compare")))))

(deftest api-graph-auto-compares-a-compare-export-png
  (let [f (temp-png* [(itxt* "simpleviz-edn-old" "{:nodes {:a {}}}")
                      (itxt* "simpleviz-edn-new" "{:nodes {:a {} :b {}}}")])]
    (serve! f)
    (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
      (is (= "added" (get-in out ["nodes" "b" "diff"])))
      (is (contains? out "compare")))))

(deftest api-graph-png-without-edn-is-a-clear-error
  (serve! "test/fixtures/plain-1x1.png")
  (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
    (is (clojure.string/includes? (get out "error" "") "no embedded simpleviz EDN"))))

(deftest api-source-serves-png-embedded-edn
  (serve! "test/fixtures/embedded.png")
  (let [resp (serve/handler {:uri "/api/source"})]
    (is (= 200 (:status resp)))
    (is (= "{:nodes {:a {}}}" (:body resp)))))

(deftest api-source-compare-png-selects-sides
  (let [f (temp-png* [(itxt* "simpleviz-edn-old" "{:nodes {:old {}}}")
                      (itxt* "simpleviz-edn-new" "{:nodes {:new {}}}")])]
    (serve! f)
    (is (= "{:nodes {:old {}}}"
           (:body (serve/handler {:uri "/api/source" :query-string "which=old"}))))
    (is (= "{:nodes {:new {}}}"
           (:body (serve/handler {:uri "/api/source"}))))))

;; --- Serving SVG exports: the same as PNGs ----------------------------
;;
;; svg* writes what svg/svg-document writes around its sources (see
;; test/fixtures/*.svg, real exports): the reader only looks at
;; <metadata>, so no drawing is needed.

(defn- svg* [sources]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
       "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"20\" height=\"20\">\n"
       "<metadata xmlns:simpleviz=\"https://github.com/sstoehrm/simpleviz\">\n"
       (apply str (map (fn [[k text]]
                         (str "<simpleviz:source key=\"" k "\">"
                              (-> text (.replace "&" "&amp;") (.replace "<" "&lt;"))
                              "</simpleviz:source>\n"))
                       sources))
       "</metadata>\n</svg>\n"))

(deftest api-graph-serves-svg-embedded-edn
  (serve! "test/fixtures/embedded.svg")
  (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
    (is (contains? (get out "nodes") "a"))
    (is (= "embedded.svg" (get out "file")))
    (is (false? (get out "editable")))
    (is (not (contains? out "compare")))))

(deftest api-graph-auto-compares-a-compare-export-svg
  (serve! "test/fixtures/compare.svg")
  (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
    (is (= "added" (get-in out ["nodes" "b" "diff"])))
    (is (contains? out "compare"))
    (is (false? (get out "editable")))))

(deftest api-source-compare-svg-selects-sides
  (serve! "test/fixtures/compare.svg")
  (is (= "{:nodes {:a {}}}" (:body (serve/handler {:uri "/api/source" :query-string "which=old"}))))
  (is (= "{:nodes {:a {} :b {}}}" (:body (serve/handler {:uri "/api/source"})))))

(deftest api-graph-svg-without-edn-is-a-clear-error
  (serve! "test/fixtures/plain.svg")
  (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
    (is (clojure.string/includes? (get out "error" "") "no embedded simpleviz EDN"))))

(deftest api-edit-refuses-svg
  (serve! "test/fixtures/embedded.svg")
  (is (= "PNG and SVG sources are read-only"
         (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops []})))) "error"))))

(deftest api-graph-suffix-compare-accepts-svg-sides
  (with-temp-dir*
    (fn [dir]
      (let [p (write! dir "x.svg" (svg* [["simpleviz-edn" "{:nodes {:a {}}}"]]))]
        (write! dir "x-next.svg" (svg* [["simpleviz-edn-new" "{:nodes {:a {} :b {}}}"]]))
        (serve! p "next")
        (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
          (is (= "added" (get-in out ["nodes" "b" "diff"])))
          (is (false? (get out "editable")))
          (is (false? (get out "editable-old"))))))))

(deftest a-ref-may-name-an-svg
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a {:ref \"sub.svg\"}}}"))
      (write! dir "sub.svg" (svg* [["simpleviz-edn" "{:nodes {:inner {}}}"]]))
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=sub.svg"})))]
        (is (nil? (get out "error")))
        (is (contains? (get out "nodes") "inner"))
        (is (false? (get out "editable")))))))

(deftest a-missing-svg-side-reads-as-read-only
  ;; by name, so an edit cannot bring an .svg holding EDN text into being
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{}") "next")
      (write! dir "root-next.edn" "{}")
      (write! dir "x-next.svg" (svg* [["simpleviz-edn" "{:nodes {:a {}}}"]]))
      (is (= "PNG and SVG sources are read-only"
             (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :path "x.svg"
                                                                      :ops [{:op "add-node" :id "b"}]}))))
                  "error")))
      (is (not (.exists (java.io.File. dir "x.svg")))))))

;; --- /api/edit: undo stack + editable flags (Task 6) ------------------

(deftest api-edit-applies-and-writes
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (reset! serve/undo-stacks {})
    (let [resp (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]}))]
      (is (= 200 (:status resp)))
      (is (true? (get (json/parse-string (:body resp)) "ok")))
      (is (clojure.string/includes? (slurp p) ":b nil")))))

(deftest api-edit-error-leaves-file-untouched
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (reset! serve/undo-stacks {})
    (let [resp (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "a"}]}))]
      (is (clojure.string/includes? (get (json/parse-string (:body resp)) "error") "already exists"))
      (is (= "{:nodes {:a nil}}" (slurp p)))
      (is (empty? (get @serve/undo-stacks p))))))

(defn- overlapping
  "Pause the first call of var `f` (after it ran) while `second-call`
  runs, then let both finish. Only scheduling is controlled; reads,
  edits and writes still use the real implementation. Returns
  [first-result second-result]; `second-call` gets 1s on its own,
  which it needs only while nothing serializes the two."
  [f first-call second-call]
  (let [original @f
        first? (atom true)
        entered (promise)
        release (promise)]
    (with-redefs-fn
      {f (fn [& args]
           (let [out (apply original args)]
             (when (compare-and-set! first? true false)
               (deliver entered true)
               (deref release 5000 nil))
             out))}
      (fn []
        (let [a (future (first-call))]
          (try
            (is (= true (deref entered 3000 nil)) "the first call reached its transaction")
            (let [b (future (second-call))]
              (deref b 1000 nil)
              (deliver release true)
              [(deref a 3000 ::timeout) (deref b 3000 ::timeout)])
            (finally (deliver release true))))))))

(defn- edit! [body]
  (json/parse-string (:body (serve/handler (edit-req body))) true))

(defn- overlapping-edits [f first-body second-body]
  (overlapping f #(edit! first-body) #(edit! second-body)))

(deftest concurrent-graph-edits-preserve-both-changes
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (is (= [{:ok true} {:ok true}]
           (overlapping-edits #'steps/apply-ops
                              {:file "new" :ops [{:op "add-node" :id "b"}]}
                              {:file "new" :ops [{:op "add-node" :id "c"}]})))
    (is (= #{:a :b :c} (set (keys (:nodes (edn/read-string (slurp p)))))))))

(deftest concurrent-undos-restore-each-snapshot-once
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (doseq [id ["b" "c"]]
      (edit! {:file "new" :ops [{:op "add-node" :id id}]}))
    (is (= [{:ok true} {:ok true}]
           (overlapping-edits (ns-resolve 'serve 'pop-undo!)
                              {:file "new" :ops [{:op "undo"}]}
                              {:file "new" :ops [{:op "undo"}]})))
    (is (= "{:nodes {:a nil}}" (slurp p)))
    (is (empty? (get @serve/undo-stacks p)))))

(deftest concurrent-first-fork-edits-read-the-created-fork
  (with-temp-dir*
    (fn [dir]
      (let [p (write! dir "g.edn" "{:nodes {:a nil}}")
            fork (str (java.io.File. dir "g-next.edn"))]
        (serve! p)
        (is (= [{:ok true} {:ok true}]
               (overlapping-edits #'steps/apply-ops
                                  {:file "new" :compare "next" :ops [{:op "add-node" :id "b"}]}
                                  {:file "new" :compare "next" :ops [{:op "add-node" :id "c"}]})))
        (is (= #{:a :b :c} (set (keys (:nodes (edn/read-string (slurp fork)))))))
        (is (= "{:nodes {:a nil}}" (slurp p)))))))

(deftest a-lock-waits-for-the-edit-in-flight
  ;; the edit found the file free; a lock granted before it writes would
  ;; let the browser write under an agent's lock
  (let [p (temp-edn "{:nodes {:a nil}}")
        path (.getPath (.getCanonicalFile (java.io.File. p)))
        seen (promise)]
    (serve! p)
    (let [[edited locked] (overlapping #'steps/apply-ops
                                       #(edit! {:file "new" :ops [{:op "add-node" :id "b"}]})
                                       #(let [out (serve/acquire-lock! path "agent" (System/currentTimeMillis))]
                                          (deliver seen (slurp p))
                                          out))]
      (is (= {:ok true} edited))
      (is (true? (:ok locked)))
      (is (str/includes? @seen ":b nil") "the lock came after the edit's write"))))

(deftest failed-graph-writes-preserve-the-file-and-undo-history
  (doseq [ops [[{:op "add-node" :id "c"}] [{:op "undo"}]]]
    (let [p (temp-edn "{:nodes {:a nil}}")
          fail-write (fn [& _] (throw (java.io.IOException. "disk full")))]
      (serve! p)
      (is (= {:ok true} (edit! {:file "new" :ops [{:op "add-node" :id "b"}]})))
      (let [before (slurp p)
            history @serve/undo-stacks]
        ;; the old writer and atomic replacement alike: a failed edit or
        ;; undo adds or consumes no undo snapshot
        (with-redefs-fn {#'clojure.core/spit fail-write
                         (ns-resolve 'serve 'write-atomically!) fail-write}
          (fn []
            (is (= {:error "disk full"} (edit! {:file "new" :ops ops})))
            (is (= history @serve/undo-stacks))))
        (is (= before (slurp p)))))))

;; --- /api/copy: what y y and x x put on the clipboard ------------------

(defn- copy-req [body]
  (assoc (edit-req body) :uri "/api/copy"))

(deftest api-copy-answers-the-selection-as-edn
  (let [p (temp-edn "{:nodes {:a {:name \"A\"} :b nil :c nil} :edges {[:a :b] nil [:a :c] nil}}")]
    (serve! p)
    (let [out (json/parse-string (:body (serve/handler (copy-req {:file "new" :ids [{:section "nodes" :id "a"}
                                                                                  {:section "nodes" :id "b"}]})))
                                 true)]
      (is (= "{:nodes {:a {:name \"A\"}\n         :b nil}\n :edges {[:a :b] nil}}\n" (:edn out)))
      (is (= [{:section "nodes" :id "a"} {:section "nodes" :id "b"}] (:ids out))))
    (is (= "unknown node \"zz\""
           (:error (json/parse-string (:body (serve/handler (copy-req {:file "new" :ids [{:section "nodes" :id "zz"}]})))
                                      true))))
    (is (= 405 (:status (serve/handler (assoc (copy-req {}) :request-method :get)))))))

(deftest api-edit-undo-restores
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (reset! serve/undo-stacks {})
    (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]}))
    (serve/handler (edit-req {:file "new" :ops [{:op "undo"}]}))
    (is (= "{:nodes {:a nil}}" (slurp p)))
    (let [resp (serve/handler (edit-req {:file "new" :ops [{:op "undo"}]}))]
      (is (= "nothing to undo" (get (json/parse-string (:body resp)) "error"))))))

(deftest api-edit-refuses-png-and-missing-old
  (serve! "test/fixtures/embedded.png")
  (is (= "PNG and SVG sources are read-only"
         (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops []})))) "error")))
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (is (clojure.string/includes?
         (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :ops []})))) "error")
         "no old file"))))

(deftest api-graph-carries-editable-flags
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (is (true? (get (json/parse-string (:body (serve/handler {:uri "/api/graph"}))) "editable"))))
  (serve! "test/fixtures/embedded.png")
  (is (false? (get (json/parse-string (:body (serve/handler {:uri "/api/graph"}))) "editable"))))

(deftest api-graph-embedded-compare-png-is-not-editable
  (let [f (temp-png* [(itxt* "simpleviz-edn-old" "{:nodes {:a {}}}")
                      (itxt* "simpleviz-edn-new" "{:nodes {:a {} :b {}}}")])]
    (serve! f)
    (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
      (is (false? (get out "editable")))
      (is (false? (get out "editable-old"))))))

;; --- /api/edit: Origin + Content-Type guard (Task 13) ------------------

(deftest api-edit-rejects-foreign-origin
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (reset! serve/undo-stacks {})
    (let [resp (serve/handler
                (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]}
                          {:headers {"origin" "http://evil.example"}}))]
      (is (= 403 (:status resp)))
      (is (= "forbidden" (:body resp)))
      (is (clojure.string/starts-with?
           (get-in resp [:headers "Content-Type"]) "text/plain"))
      (is (= "{:nodes {:a nil}}" (slurp p))))))

(deftest api-edit-accepts-local-origins
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (doseq [origin ["http://localhost:7373" "http://127.0.0.1:7373"]]
      (serve! p)
      (reset! serve/undo-stacks {})
      (spit p "{:nodes {:a nil}}")
      (let [resp (serve/handler
                  (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]}
                            {:headers {"origin" origin}}))]
        (is (= 200 (:status resp)))
        (is (true? (get (json/parse-string (:body resp)) "ok")))))))

(deftest api-edit-rejects-missing-content-type
  (let [p (temp-edn "{:nodes {:a nil}}")]
    (serve! p)
    (reset! serve/undo-stacks {})
    (let [resp (serve/handler
                (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]}
                          {:headers {"content-type" nil}}))]
      (is (= 415 (:status resp)))
      (is (= "unsupported media type" (:body resp)))
      (is (clojure.string/starts-with?
           (get-in resp [:headers "Content-Type"]) "text/plain"))
      (is (= "{:nodes {:a nil}}" (slurp p))))))

;; --- e2e: edit round-trip through the file to /api/graph (Task 12) ----

(deftest e2e-edit-roundtrip
  (let [p (temp-edn "{:nodes {:web {:name \"Web\"}} ;; a comment\n :edges {}}")]
    (serve! p)
    (reset! serve/undo-stacks {})
    (serve/handler (edit-req {:file "new"
                              :ops [{:op "add-node" :id "api"}
                                    {:op "add-edge" :from "web" :to "api" :direction "->"}]}))
    (let [g (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
      (is (contains? (get g "nodes") "api"))
      (is (= 1 (count (get g "edges")))))
    (is (clojure.string/includes? (slurp p) ";; a comment"))))

;; --- --debug flag, crash guard, edit log ------------------------------

(deftest parse-args-accepts-debug-flag
  (is (= {:file "g.edn" :suffix nil :port 7373 :debug true} (serve/parse-args ["g.edn" "--debug"])))
  (is (= {:file "g.edn" :suffix nil :port 9000 :debug true} (serve/parse-args ["--debug" "g.edn" "-p" "9000"])))
  (is (= {:file "a.edn" :suffix "next" :port 7373 :debug true}
         (serve/parse-args ["a.edn" "next" "--debug"]))))

(defn- with-log-dir* [f]
  (let [d (str (babashka.fs/create-temp-dir {:prefix "serve-test-log"}))]
    (log/clear!)
    (try (f d) (finally (log/clear!) (babashka.fs/delete-tree d)))))

(deftest guard-turns-uncaught-exception-into-500-and-crash-report
  (with-log-dir*
    (fn [d]
      (log/init! {:dir d :debug false :header "hdr"})
      (let [h (serve/guard (fn [_] (throw (ex-info "kaboom" {}))))
            resp (h {:request-method :get :uri "/api/graph"})]
        (is (= 500 (:status resp)))
        (is (= "kaboom" (get (json/parse-string (:body resp)) "error")))
        (let [[report] (map str (babashka.fs/glob d "crash-*.log"))]
          (is (some? report))
          (is (re-find #"GET /api/graph" (slurp report)))
          (is (re-find #"kaboom" (slurp report))))))))

(deftest guard-passes-normal-responses-through
  (is (= {:status 200 :body "ok"} ((serve/guard (fn [_] {:status 200 :body "ok"})) {:uri "/"}))))

(deftest edit-request-is-logged-with-ops-and-result
  (with-log-dir*
    (fn [d]
      (let [run (log/init! {:dir d :debug true :header "hdr"})
            g (java.io.File/createTempFile "serve-test" ".edn")]
        (.deleteOnExit g)
        (spit g "{:nodes {:a {:name \"A\"} :b {:name \"B\"}} :edges {} :boxes {}}")
        (serve! (str g))
        (serve/handler {:request-method :post :uri "/api/edit"
                        :headers {"content-type" "application/json"}
                        :body (java.io.ByteArrayInputStream.
                               (.getBytes (json/generate-string
                                           {:file "new"
                                            :ops [{:op "delete" :section "nodes" :id "b"}]})))})
        (let [line (->> (slurp run) clojure.string/split-lines (filter #(re-find #" edit " %)) first)]
          (is (some? line))
          (is (re-find #"\"op\":\"delete\"" line))
          (is (re-find #"\"result\":\{\"ok\":true\}" line)))))))

(deftest guard-names-the-exception-class-when-it-has-no-message
  (with-log-dir*
    (fn [d]
      (log/init! {:dir d :debug false :header "hdr"})
      (let [resp ((serve/guard (fn [_] (throw (NullPointerException.)))) {:uri "/x"})]
        (is (= "java.lang.NullPointerException"
               (get (json/parse-string (:body resp)) "error")))))))

(deftest guard-logs-rejected-requests-as-errors
  (with-log-dir*
    (fn [d]
      (let [run (log/init! {:dir d :debug true :header "hdr"})]
        ((serve/guard (fn [_] {:status 415 :body "unsupported media type"}))
         {:request-method :post :uri "/api/edit"})
        (is (re-find #" error .*\"status\":415" (slurp run)))))))

(deftest cli-spec-treats-debug-as-a-bare-flag
  (is (= {:args ["g.edn"] :opts {:debug true}}
         (babashka.cli/parse-args ["--debug" "g.edn"] serve/cli-spec))))

(def refs-root (.getCanonicalFile (java.io.File. "test/fixtures/refs")))

(deftest resolve-path-accepts-files-below-the-root
  (is (= (.getCanonicalFile (java.io.File. "test/fixtures/refs/root.edn"))
         (serve/resolve-path refs-root "root.edn")))
  (is (= (.getCanonicalFile (java.io.File. "test/fixtures/refs/sub/api.edn"))
         (serve/resolve-path refs-root "sub/api.edn")))
  ;; .. is fine while the result stays below the root
  (is (= (.getCanonicalFile (java.io.File. "test/fixtures/refs/root.edn"))
         (serve/resolve-path refs-root "sub/../root.edn"))))

(deftest resolve-path-refuses-escapes-absolutes-types-and-missing
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"leaves the served folder"
                        (serve/resolve-path refs-root "../embedded.png")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"absolute"
                        (serve/resolve-path refs-root (.getPath (java.io.File. refs-root "root.edn")))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not an .edn, .png or .svg"
                        (serve/resolve-path refs-root "notes.txt")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no such file"
                        (serve/resolve-path refs-root "sub/missing.edn")))
  ;; a directory is not a file: extension check runs first, so a
  ;; directory named "sub" (no .edn/.png extension) fails there
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not an .edn, .png or .svg"
                        (serve/resolve-path refs-root "sub")))
  ;; a file with no dot at all in its name has no extension to match —
  ;; refused the same way as a wrong extension, not treated as a
  ;; directory-style special case
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not an .edn, .png or .svg"
                        (serve/resolve-path refs-root "edn"))))

(deftest resolve-path-refuses-a-symlink-that-escapes-the-root
  (let [tmp (str (babashka.fs/create-temp-dir {:prefix "simpleviz-symlink-test"}))
        root (java.io.File. tmp "root")
        outside (java.io.File. tmp "outside")
        secret (java.io.File. outside "secret.edn")]
    (try
      (.mkdirs root)
      (.mkdirs outside)
      (spit secret "{}")
      (try
        (java.nio.file.Files/createSymbolicLink
         (.toPath (java.io.File. root "link.edn"))
         (java.nio.file.Paths/get "../outside/secret.edn" (make-array String 0))
         (make-array java.nio.file.attribute.FileAttribute 0))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"leaves the served folder"
                              (serve/resolve-path root "link.edn")))
        (catch Exception _
          ;; symlink creation unsupported on this filesystem — skip, don't fail
          (is true)))
      (finally (babashka.fs/delete-tree tmp)))))

(deftest sides-resolves-through-a-symlinked-root-file
  ;; bb serve ~/link.edn where link.edn symlinks into another dir: the
  ;; root-relative name must be the canonical (real) basename, not the
  ;; raw basename of the symlink path, or resolve-path looks for a file
  ;; that doesn't exist under the real dir.
  (let [tmp (str (babashka.fs/create-temp-dir {:prefix "simpleviz-root-symlink-test"}))
        real (java.io.File. tmp "real")
        elsewhere (java.io.File. tmp "elsewhere")
        g (java.io.File. real "g.edn")
        link (java.io.File. elsewhere "link.edn")]
    (try
      (.mkdirs real)
      (.mkdirs elsewhere)
      (spit g "{:nodes {:a nil}}")
      (let [created? (try
                       (java.nio.file.Files/createSymbolicLink
                        (.toPath link) (.toPath g)
                        (make-array java.nio.file.attribute.FileAttribute 0))
                       true
                       (catch Exception _ false))]
        (if created?
          (do
            (serve! (.getPath link))
            (is (= "g.edn" (.getName (:new (serve/sides nil)))))
            (is (= "g.edn" (get (json/parse-string (:body (serve/handler {:uri "/api/graph"}))) "path")))
            (is (= {"path" "g.edn" "dir" (.getCanonicalPath real)}
                   (json/parse-string (:body (serve/handler {:uri "/api/root"}))))))
          ;; symlink creation unsupported on this filesystem — skip, don't fail
          (is true)))
      (finally (babashka.fs/delete-tree tmp)))))

;; --- ?file= parameter and edit :path (Task 2) -------------------------

(defn- refs-mode!
  "Serve the refs fixture tree in single-file mode."
  []
  (serve! "test/fixtures/refs/root.edn"))

(deftest api-graph-file-param-serves-a-file-below-the-root
  (refs-mode!)
  (let [root (json/parse-string (:body (serve/handler {:uri "/api/graph"})))
        sub (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=sub%2Fapi.edn"})))]
    (is (= "root.edn" (get root "path")))
    (is (= "API" (get-in root ["nodes" "api" "name"])))
    (is (= "sub/api.edn" (get sub "path")))
    (is (= "api.edn" (get sub "file")))
    (is (= "Handler" (get-in sub ["nodes" "handler" "attrs" "name"])))
    (is (true? (get sub "editable")))))

(deftest api-graph-file-param-refusals-are-error-payloads
  (refs-mode!)
  (let [escape (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=..%2Fembedded.png"})))
        missing (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=sub%2Fnope.edn"})))
        txt (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=notes.txt"})))]
    (is (clojure.string/includes? (get escape "error") "leaves the served folder"))
    (is (clojure.string/includes? (get missing "error") "no such file"))
    (is (clojure.string/includes? (get txt "error") "not an .edn, .png or .svg"))))

(deftest api-version-file-param
  (refs-mode!)
  (let [sub (java.io.File. "test/fixtures/refs/sub/api.edn")
        ok (json/parse-string (:body (serve/handler {:uri "/api/version" :query-string "file=sub%2Fapi.edn"})))
        bad (json/parse-string (:body (serve/handler {:uri "/api/version" :query-string "file=..%2Fembedded.png"})))]
    (is (= (.lastModified sub) (get ok "mtime")))
    (is (= 0 (get bad "mtime")))))

(deftest api-source-file-param
  (refs-mode!)
  (is (= (slurp "test/fixtures/refs/sub/deep/db.edn")
         (:body (serve/handler {:uri "/api/source" :query-string "file=sub%2Fdeep%2Fdb.edn"}))))
  (is (= 404 (:status (serve/handler {:uri "/api/source" :query-string "file=..%2Fembedded.png"})))))

(deftest api-edit-path-edits-that-file-with-its-own-undo
  ;; copy the tree so the edit does not touch the fixture
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "refs" (make-array java.nio.file.attribute.FileAttribute 0)))
        root (java.io.File. dir "root.edn")
        sub (java.io.File. dir "sub/api.edn")]
    (.mkdirs (.getParentFile sub))
    (spit root "{:nodes {:api {:ref \"sub/api.edn\"}}}")
    (spit sub "{:nodes {:handler nil}}")
    (serve! (.getPath root))
    (let [resp (serve/handler (edit-req {:file "new" :path "sub/api.edn" :ops [{:op "add-node" :id "b"}]}))]
      (is (true? (get (json/parse-string (:body resp)) "ok")))
      (is (clojure.string/includes? (slurp sub) ":b nil"))
      (is (= "{:nodes {:api {:ref \"sub/api.edn\"}}}" (slurp root))))
    ;; undo on the sub file only
    (serve/handler (edit-req {:file "new" :path "sub/api.edn" :ops [{:op "undo"}]}))
    (is (= "{:nodes {:handler nil}}" (slurp sub)))
    ;; the root has nothing to undo
    (is (= "nothing to undo"
           (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops [{:op "undo"}]})))) "error")))
    ;; an escaping path is refused before anything is written
    (is (clojure.string/includes?
         (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "../x.edn" :ops [{:op "add-node" :id "c"}]})))) "error")
         "leaves the served folder"))))

(deftest api-edit-undo-shared-between-file-and-path
  ;; copy the tree so the edit does not touch the fixture
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "refs" (make-array java.nio.file.attribute.FileAttribute 0)))
        root (java.io.File. dir "root.edn")
        sub (java.io.File. dir "sub/api.edn")
        original "{:nodes {:api {:ref \"sub/api.edn\"}}}"]
    (.mkdirs (.getParentFile sub))
    (spit root original)
    (spit sub "{:nodes {:handler nil}}")
    ;; the raw :new path carries a redundant "." segment so it differs
    ;; textually from resolve-path's canonical form — reproducing how a
    ;; non-canonical CLI arg differs from the canonical path a `path`-based
    ;; edit resolves to
    (serve! (str (.getPath dir) "/./root.edn"))
    ;; edit via `file`, undo via `path` — one shared undo stack
    (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]}))
    (is (clojure.string/includes? (slurp root) ":b nil"))
    (serve/handler (edit-req {:file "new" :path "root.edn" :ops [{:op "undo"}]}))
    (is (= original (slurp root)))
    ;; the reverse direction: edit via `path`, undo via `file`
    (serve/handler (edit-req {:file "new" :path "root.edn" :ops [{:op "add-node" :id "c"}]}))
    (is (clojure.string/includes? (slurp root) ":c nil"))
    (serve/handler (edit-req {:file "new" :ops [{:op "undo"}]}))
    (is (= original (slurp root)))))

;; --- suffix compare with refs ------------------------------------------

(defn- suffix-tree!
  "A root with a forked ref target, an unforked one, and a fork-only one,
  written under `dir`."
  [dir]
  (let [p (write! dir "root.edn" "{:nodes {:api {:ref \"sub/api.edn\"} :lone {:ref \"lone.edn\"} :fresh {:ref \"fresh.edn\"}}}")]
    (write! dir "root-next.edn" "{:nodes {:api {:ref \"sub/api.edn\"} :lone {:ref \"lone.edn\"} :fresh {:ref \"fresh.edn\"} :added nil}}")
    (write! dir "sub/api.edn" "{:nodes {:h nil}}")
    (write! dir "sub/api-next.edn" "{:nodes {:h nil :h2 nil}}")
    (write! dir "lone.edn" "{:nodes {:l nil}}")
    (write! dir "fresh-next.edn" "{:nodes {:f nil}}")
    (serve! p "next")
    dir))

(deftest sides-pairs-a-path-with-its-fork
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (let [root (serve/sides nil)
            sub (serve/sides "sub/api.edn")]
        (is (= "root.edn" (.getName (:old root))))
        (is (= "root-next.edn" (.getName (:new root))))
        (is (= "api.edn" (.getName (:old sub))))
        (is (= "api-next.edn" (.getName (:new sub))))
        ;; a referenced file may lack one side: both Files come back
        (is (= ["lone.edn" "lone-next.edn"] (map #(.getName %) ((juxt :old :new) (serve/sides "lone.edn")))))
        (is (not (.isFile (:new (serve/sides "lone.edn")))))
        (is (not (.isFile (:old (serve/sides "fresh.edn")))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^no such file: nowhere\.edn$"
                              (serve/sides "nowhere.edn")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"leaves the served folder"
                              (serve/sides "../x.edn")))
        (serve! (.getPath (java.io.File. dir "root.edn")))
        (is (nil? (:old (serve/sides nil))))
        (is (= "api.edn" (.getName (:new (serve/sides "sub/api.edn")))))))))

(deftest api-graph-file-param-compares-the-pair-in-suffix-mode
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (let [sub (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=sub%2Fapi.edn"})))
            lone (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=lone.edn"})))
            fresh (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=fresh.edn"})))]
        (is (= {"old" "sub/api.edn" "new" "sub/api-next.edn"} (get sub "compare")))
        (is (= "sub/api.edn" (get sub "path")))
        (is (= "api-next.edn" (get sub "file")))
        (is (= "added" (get-in sub ["nodes" "h2" "diff"])))
        (is (true? (get sub "editable")))
        (is (true? (get sub "editable-old")))
        ;; no fork: the original compared with itself, nothing changed
        (is (nil? (get lone "error")))
        (is (= {"old" "lone.edn" "new" "lone-next.edn"} (get lone "compare")))
        (is (nil? (get-in lone ["nodes" "l" "diff"])))
        ;; no original: everything in the fork is added
        (is (= "added" (get-in fresh ["nodes" "f" "diff"])))))))

(deftest api-version-and-source-per-side-in-suffix-mode
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (let [old (java.io.File. dir "sub/api.edn")
            new (java.io.File. dir "sub/api-next.edn")]
        (is (= (str (.lastModified old) "-" (.lastModified new))
               (get (json/parse-string (:body (serve/handler {:uri "/api/version" :query-string "file=sub%2Fapi.edn"}))) "mtime")))
        (is (= (str (.lastModified (java.io.File. dir "lone.edn")) "-0")
               (get (json/parse-string (:body (serve/handler {:uri "/api/version" :query-string "file=lone.edn"}))) "mtime")))
        (is (= 0 (get (json/parse-string (:body (serve/handler {:uri "/api/version" :query-string "file=nowhere.edn"}))) "mtime")))
        (is (= (slurp old) (:body (serve/handler {:uri "/api/source" :query-string "file=sub%2Fapi.edn&which=old"}))))
        (is (= (slurp new) (:body (serve/handler {:uri "/api/source" :query-string "file=sub%2Fapi.edn&which=new"}))))
        (is (= (slurp new) (:body (serve/handler {:uri "/api/source" :query-string "file=sub%2Fapi.edn"}))))
        ;; a missing fork reads as its original, a missing original as empty
        (is (= "{:nodes {:l nil}}" (:body (serve/handler {:uri "/api/source" :query-string "file=lone.edn"}))))
        (is (= serve/empty-graph (:body (serve/handler {:uri "/api/source" :query-string "file=fresh.edn&which=old"}))))
        (is (= 404 (:status (serve/handler {:uri "/api/source" :query-string "file=nowhere.edn"}))))))))

(deftest api-edit-path-and-file-pick-the-side-in-suffix-mode
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (let [old (java.io.File. dir "sub/api.edn")
            new (java.io.File. dir "sub/api-next.edn")]
        (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :path "sub/api.edn" :ops [{:op "add-node" :id "o"}]})))) "ok")))
        (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "sub/api.edn" :ops [{:op "add-node" :id "n"}]})))) "ok")))
        (is (clojure.string/includes? (slurp old) ":o nil"))
        (is (not (clojure.string/includes? (slurp old) ":n nil")))
        (is (clojure.string/includes? (slurp new) ":n nil"))
        ;; independent undo stacks
        (serve/handler (edit-req {:file "old" :path "sub/api.edn" :ops [{:op "undo"}]}))
        (is (= "{:nodes {:h nil}}" (slurp old)))
        (is (clojure.string/includes? (slurp new) ":n nil"))
        ;; the root keeps the strict check
        (.delete (java.io.File. dir "root-next.edn"))
        (is (= "no root-next.edn — create it with: simpleviz fork root.edn next"
               (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "z"}]})))) "error")))))))

(deftest api-edit-creates-the-missing-side-in-suffix-mode
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      ;; new side missing: the fork starts as a copy of the original
      (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "lone.edn" :ops [{:op "add-node" :id "z"}]})))) "ok")))
      (is (= "{:nodes {:l nil}}" (slurp (java.io.File. dir "lone.edn"))))
      (let [fork (slurp (java.io.File. dir "lone-next.edn"))]
        (is (clojure.string/includes? fork ":l nil"))
        (is (clojure.string/includes? fork ":z nil")))
      ;; old side missing: the original starts empty
      (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :path "fresh.edn" :ops [{:op "add-node" :id "o"}]})))) "ok")))
      (is (clojure.string/includes? (slurp (java.io.File. dir "fresh.edn")) ":o nil"))
      (is (= "{:nodes {:f nil}}" (slurp (java.io.File. dir "fresh-next.edn"))))
      ;; a failed edit creates nothing
      (write! dir "solo.edn" "{:nodes {:s nil}}")
      (is (some? (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "solo.edn" :ops [{:op "bogus"}]})))) "error")))
      (is (not (.exists (java.io.File. dir "solo-next.edn")))))))

(defn- create-req [body & [opts]]
  (assoc (edit-req body opts) :uri "/api/create"))

(defn- create! [body]
  (json/parse-string (:body (serve/handler (create-req body)))))

(deftest api-create-writes-an-empty-graph-with-its-folders
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a {:ref \"deep/er/new.edn\"}}}"))
      (is (= {"ok" true "created" "deep/er/new.edn"} (create! {:path "deep/er/new.edn" :file "new"})))
      (is (= serve/empty-graph (slurp (java.io.File. dir "deep/er/new.edn"))))
      ;; the new file is editable right away
      (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "deep/er/new.edn" :ops [{:op "add-node" :id "n"}]})))) "ok")))
      (is (contains? (get (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=deep%2Fer%2Fnew.edn"}))) "nodes") "n")))))

(deftest api-create-never-overwrites
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a nil}}"))
      (write! dir "there.edn" "{:nodes {:keep nil}}")
      (is (= {"ok" true "created" nil} (create! {:path "there.edn" :file "new"})))
      (is (= "{:nodes {:keep nil}}" (slurp (java.io.File. dir "there.edn")))))))

(deftest api-create-refusals
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a nil}}"))
      (is (re-find #"leaves the served folder" (get (create! {:path "../x.edn" :file "new"}) "error")))
      (is (re-find #"not an \.edn, \.png or \.svg" (get (create! {:path "x.txt" :file "new"}) "error")))
      (is (= "PNG and SVG files cannot be created" (get (create! {:path "x.png" :file "new"}) "error")))
      (is (= "PNG and SVG files cannot be created" (get (create! {:path "x.svg" :file "new"}) "error")))
      (is (not (.exists (java.io.File. dir "x.svg"))))
      (is (= "path required" (get (create! {:file "new"}) "error")))
      (is (not (.exists (java.io.File. dir "x.png"))))
      (let [resp (serve/handler (create-req {:path "y.edn" :file "new"} {:headers {"origin" "http://evil.example"}}))]
        (is (= 403 (:status resp)))
        (is (not (.exists (java.io.File. dir "y.edn")))))
      (is (= 405 (:status (serve/handler {:uri "/api/create" :request-method :get})))))))

(deftest api-create-in-suffix-mode-follows-the-edit-side
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (is (= {"ok" true "created" "a/n-next.edn"} (create! {:path "a/n.edn" :file "new"})))
      (is (.isFile (java.io.File. dir "a/n-next.edn")))
      (is (not (.exists (java.io.File. dir "a/n.edn"))))
      (is (= {"ok" true "created" "a/o.edn"} (create! {:path "a/o.edn" :file "old"})))
      (is (.isFile (java.io.File. dir "a/o.edn")))
      (is (not (.exists (java.io.File. dir "a/o-next.edn"))))
      ;; either side existing means there is nothing to create: an empty
      ;; fork next to an original would show everything as removed
      (is (= {"ok" true "created" nil} (create! {:path "lone.edn" :file "new"})))
      (is (not (.exists (java.io.File. dir "lone-next.edn"))))
      (is (= {"ok" true "created" nil} (create! {:path "fresh.edn" :file "old"})))
      (is (not (.exists (java.io.File. dir "fresh.edn"))))
      ;; both created files open as an unchanged comparison
      (is (nil? (get (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=a%2Fn.edn"}))) "error"))))))

(deftest api-create-copies-from-an-existing-graph
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a nil}}"))
      (write! dir "lib/tpl.edn" "{:nodes {:t {:ref \"x.edn\"}}}\n")
      (is (= {"ok" true "created" "docs/new.edn"} (create! {:path "docs/new.edn" :file "new" :from "lib/tpl.edn"})))
      ;; a byte copy: refs stay as written
      (is (= "{:nodes {:t {:ref \"x.edn\"}}}\n" (slurp (java.io.File. dir "docs/new.edn"))))
      ;; never overwrites
      (is (= {"ok" true "created" nil} (create! {:path "docs/new.edn" :file "new" :from "root.edn"})))
      (is (= "{:nodes {:t {:ref \"x.edn\"}}}\n" (slurp (java.io.File. dir "docs/new.edn")))))))

(deftest api-create-from-refusals
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a nil}}"))
      (write! dir "pic.png" "not really")
      (is (re-find #"no such file" (get (create! {:path "n.edn" :file "new" :from "gone.edn"}) "error")))
      (is (re-find #"leaves the served folder" (get (create! {:path "n.edn" :file "new" :from "../x.edn"}) "error")))
      (is (re-find #"not an \.edn file" (get (create! {:path "n.edn" :file "new" :from "pic.png"}) "error")))
      (is (not (.exists (java.io.File. dir "n.edn"))))))
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (is (= "copying is not available in a comparison"
             (get (create! {:path "a/n.edn" :file "new" :from "lone.edn"}) "error")))
      (is (not (.exists (java.io.File. dir "a/n-next.edn")))))))

(deftest api-create-refuses-the-path-before-the-copy
  ;; a request wrong in both ways gets the path's error, not "copying is
  ;; not available in a comparison" or the source's
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (is (= "sub/api-next.edn is the fork of sub/api.edn — ref the original"
             (get (create! {:path "sub/api-next.edn" :file "new" :from "lone.edn"}) "error")))
      (is (= "n.txt is not an .edn, .png or .svg file"
             (get (create! {:path "n.txt" :file "new" :from "lone.edn"}) "error")))
      (is (= "PNG and SVG files cannot be created"
             (get (create! {:path "x.png" :file "new" :from "lone.edn"}) "error")))
      (is (not (.exists (java.io.File. dir "n.txt"))))
      (is (not (.exists (java.io.File. dir "n-next.txt"))))
      (is (not (.exists (java.io.File. dir "x-next.png"))))))
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a nil}}"))
      (is (= "PNG and SVG files cannot be created"
             (get (create! {:path "x.svg" :file "new" :from "gone.edn"}) "error")))
      (is (not (.exists (java.io.File. dir "x.svg")))))))

(defn- graphs [path]
  (json/parse-string (:body (serve/handler {:uri "/api/graphs" :request-method :get
                                            :query-string (str "path=" (java.net.URLEncoder/encode path "UTF-8"))}))))

(deftest api-graphs-lists-the-graphs-a-new-one-can-copy
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a nil}}"))
      (write! dir "docs/talk.md" "# t")
      (write! dir "docs/sub/b.edn" "{}")
      (write! dir "a.EDN" "{}")
      (write! dir "pic.png" "x")
      (write! dir ".git/hidden.edn" "{}")
      (write! dir "node_modules/pkg/dep.edn" "{}")
      (is (= {"exists" false "files" ["a.EDN" "docs/sub/b.edn" "root.edn"] "truncated" false}
             (graphs "docs/new.edn")))
      ;; a graph that is there needs no choices
      (is (= {"exists" true "files" [] "truncated" false} (graphs "docs/sub/b.edn")))
      (is (re-find #"leaves the served folder" (get (graphs "../x.edn") "error"))))))

(deftest api-graphs-in-suffix-mode-offers-no-copies
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      ;; create refuses copying in a comparison
      (is (= {"exists" false "files" [] "truncated" false} (graphs "a/n.edn")))
      ;; a fork alone counts as there
      (is (true? (get (graphs "fresh.edn") "exists"))))))

(deftest api-graphs-and-create-under-a-links-own-compare
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "root.edn" "{:nodes {:a nil}}"))
      (write! dir "only-next.edn" "{}")
      (let [g (fn [q] (json/parse-string (:body (serve/handler {:uri "/api/graphs" :request-method :get :query-string q}))))]
        ;; a fork alone counts as there under the link's compare, not without it
        (is (true? (get (g "path=only.edn&compare=next") "exists")))
        (is (false? (get (g "path=only.edn") "exists")))
        ;; no copies offered in a comparison
        (is (= [] (get (g "path=n.edn&compare=next") "files")))
        (is (re-find #"invalid compare suffix" (get (g "path=n.edn&compare=-x") "error"))))
      (is (= "copying is not available in a comparison"
             (get (create! {:path "n.edn" :file "new" :compare "next" :from "root.edn"}) "error")))
      (is (not (.exists (java.io.File. dir "n-next.edn")))))))

(deftest api-edit-without-path-picks-the-root-sides-in-suffix-mode
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (let [root (java.io.File. dir "root.edn")
            root-next (java.io.File. dir "root-next.edn")]
        (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :ops [{:op "add-node" :id "r"}]})))) "ok")))
        (is (clojure.string/includes? (slurp root) ":r nil"))
        (is (not (clojure.string/includes? (slurp root-next) ":r nil")))
        (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "s"}]})))) "ok")))
        (is (clojure.string/includes? (slurp root-next) ":s nil"))
        (is (not (clojure.string/includes? (slurp root) ":s nil")))))))

;; --- Advisory write locks (/api/lock, /api/unlock) --------------------

(defn- lock-req
  "A POST to /api/lock or /api/unlock, shaped like edit-req."
  [uri body]
  (assoc (edit-req body) :uri uri))

(defn- lock-resp [uri body]
  (let [resp (serve/handler (lock-req uri body))]
    [(:status resp) (json/parse-string (:body resp))]))

(deftest api-lock-grants-renews-and-refuses-a-second-owner
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (is (= [200 {"ok" true "ttl" 60}] (lock-resp "/api/lock" {:owner "a"})))
      (is (= [200 {"ok" true "ttl" 60}] (lock-resp "/api/lock" {:owner "a" :path "g.edn"})) "same owner renews")
      (is (= [409 {"error" "locked by a" "owner" "a"}] (lock-resp "/api/lock" {:owner "b"}))))))

(deftest api-lock-is-per-file
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (write! dir "sub/h.edn" "{:nodes {:h nil}}")
      (is (= 200 (first (lock-resp "/api/lock" {:owner "a"}))))
      (is (= 200 (first (lock-resp "/api/lock" {:owner "b" :path "sub/h.edn"})))))))

(deftest api-unlock-releases-only-for-the-owner
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (is (= [200 {"ok" true}] (lock-resp "/api/unlock" {:owner "a"})) "nothing held is fine")
      (lock-resp "/api/lock" {:owner "a"})
      (is (= [409 {"error" "locked by a" "owner" "a"}] (lock-resp "/api/unlock" {:owner "b"})))
      (is (= [200 {"ok" true}] (lock-resp "/api/unlock" {:owner "a"})))
      (is (= 200 (first (lock-resp "/api/lock" {:owner "b"})))))))

(deftest expired-lock-can-be-taken-over
  (is (= {:ok true :ttl 60} (do (reset! serve/locks {}) (serve/acquire-lock! "/x.edn" "a" 1000))))
  (is (= {:error "locked by a" :owner "a"} (serve/acquire-lock! "/x.edn" "b" (+ 1000 59999))))
  (is (= {:ok true :ttl 60} (serve/acquire-lock! "/x.edn" "b" (+ 1000 60000)))))

(deftest api-lock-refuses-bad-requests
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (is (= [400 {"error" "owner must be a non-empty string"}] (lock-resp "/api/lock" {})))
      (is (= [400 {"error" "owner must be a non-empty string"}] (lock-resp "/api/lock" {:owner ""})))
      (is (= [400 {"error" "../x.edn leaves the served folder"}] (lock-resp "/api/lock" {:owner "a" :path "../x.edn"})))
      (is (= 405 (:status (serve/handler {:uri "/api/lock" :request-method :get}))))
      (is (= 405 (:status (serve/handler {:uri "/api/unlock" :request-method :get}))))
      (is (= 403 (:status (serve/handler (assoc-in (lock-req "/api/lock" {:owner "a"})
                                                   [:headers "origin"] "http://evil.example"))))))))

(deftest api-edit-is-refused-while-the-file-is-locked
  (with-temp-dir*
    (fn [dir]
      (let [p (write! dir "g.edn" "{:nodes {:a nil}}")]
        (serve! p)
        (lock-resp "/api/lock" {:owner "agent"})
        (is (= "locked by agent"
               (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]})))) "error")))
        (is (= "locked by agent"
               (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops [{:op "undo"}]})))) "error")))
        (is (= "{:nodes {:a nil}}" (slurp p)))
        (lock-resp "/api/unlock" {:owner "agent"})
        (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]})))) "ok")))))))

(deftest api-edit-lock-follows-the-compare-side
  (with-temp-dir*
    (fn [dir]
      (let [p (write! dir "g.edn" "{:nodes {:a nil}}")]
        (write! dir "g-next.edn" "{:nodes {:a nil}}")
        (serve! p "next")
        (lock-resp "/api/lock" {:owner "agent" :path "g-next.edn"})
        (is (= "locked by agent"
               (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :ops [{:op "add-node" :id "b"}]})))) "error")))
        (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :ops [{:op "add-node" :id "b"}]})))) "ok")))))))

(defn- symlink! [dir rel target]
  (java.nio.file.Files/createSymbolicLink
   (.toPath (java.io.File. dir rel)) (.toPath (java.io.File. target))
   (make-array java.nio.file.attribute.FileAttribute 0)))

(deftest a-dangling-symlink-cannot-carry-a-write-out-of-the-served-folder
  (with-temp-dir*
    (fn [outer]
      (let [dir (java.io.File. outer "served")
            outside (java.io.File. outer "outside")]
        (.mkdirs outside)
        (suffix-tree! dir)
        ;; canonicalization leaves a link with a missing target alone, so
        ;; containment alone would let these through
        (symlink! dir "dang.edn" "../outside/evil.edn")
        (symlink! dir "lone-next.edn" "../outside/evil2.edn")
        (is (re-find #"symlink" (get (create! {:path "dang.edn" :file "old"}) "error")))
        (is (re-find #"symlink"
                     (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "lone.edn" :ops [{:op "add-node" :id "z"}]})))) "error")))
        (is (empty? (.list outside)))))))

(deftest a-missing-png-side-is-read-only
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (write! dir "pic-next.png" (png-bytes* [(itxt* "simpleviz-edn" "{:nodes {:p nil}}")]))
      (let [g (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=pic.png"})))]
        (is (nil? (get g "error")))
        (is (false? (get g "editable-old"))))
      (is (= "PNG and SVG sources are read-only"
             (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :path "pic.png" :ops [{:op "add-node" :id "z"}]})))) "error")))
      (is (not (.exists (java.io.File. dir "pic.png")))))))

(deftest undo-does-not-bring-back-a-deleted-file
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (serve/handler (edit-req {:file "new" :path "lone.edn" :ops [{:op "add-node" :id "z"}]}))
      (.delete (java.io.File. dir "lone-next.edn"))
      (is (= "nothing to undo"
             (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "lone.edn" :ops [{:op "undo"}]})))) "error")))
      (is (not (.exists (java.io.File. dir "lone-next.edn")))))))

(deftest a-failed-edit-to-a-missing-original-creates-nothing
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (is (some? (get (json/parse-string (:body (serve/handler (edit-req {:file "old" :path "fresh.edn" :ops [{:op "bogus"}]})))) "error")))
      (is (not (.exists (java.io.File. dir "fresh.edn")))))))

(deftest a-ref-naming-a-fork-is-refused-in-suffix-mode
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (let [msg "sub/api-next.edn is the fork of sub/api.edn — ref the original"]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is the fork of" (serve/sides "sub/api-next.edn")))
        (is (= msg (get (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=sub%2Fapi-next.edn"}))) "error")))
        (is (= msg (get (create! {:path "sub/api-next.edn" :file "new"}) "error")))
        (is (not (.exists (java.io.File. dir "sub/api-next-next.edn"))))
        ;; a name that merely ends in the suffix is fine
        (write! dir "connext.edn" "{:nodes {:c nil}}")
        (is (nil? (get (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=connext.edn"}))) "error")))
        ;; without a suffix nothing is a fork
        (serve! (.getPath (java.io.File. dir "root.edn")))
        (is (= "api-next.edn" (.getName (:new (serve/sides "sub/api-next.edn")))))))))

(defn- api-errors
  "GET /api/errors (with an optional query string), parsed."
  ([] (api-errors nil))
  ([qs] (json/parse-string (:body (serve/handler {:uri "/api/errors" :query-string qs})))))

(deftest api-errors-clean-file-reports-nothing
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a {} :b {}} :edges {[:a :b] {}}}"))
      (is (= {"error" nil "warnings" []} (api-errors))))))

(deftest api-errors-reports-the-validation-warnings-only
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a {}} :edges {[:a :zz] {}}}"))
      (let [out (api-errors)]
        (is (= #{"error" "warnings"} (set (keys out))) "no graph payload")
        (is (nil? (get out "error")))
        (is (= 1 (count (get out "warnings"))))
        (is (clojure.string/includes? (first (get out "warnings")) "zz"))))))

(deftest api-errors-reports-a-parse-error
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a {}"))
      (let [out (api-errors)]
        (is (string? (get out "error")))
        (is (= [] (get out "warnings")))))))

(deftest api-errors-file-param-checks-a-referenced-file
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a {:ref \"sub/x.edn\"}}}"))
      (write! dir "sub/x.edn" "{:boxes {:b {:components #{:missing}}}}")
      (let [out (api-errors "file=sub%2Fx.edn")]
        (is (nil? (get out "error")))
        (is (= 1 (count (get out "warnings"))))
        (is (clojure.string/includes? (first (get out "warnings")) "missing")))
      (is (clojure.string/includes? (get (api-errors "file=..%2Fx.edn") "error")
                                    "leaves the served folder")))))

(deftest api-errors-compare-mode-names-the-file-of-each-warning
  (with-temp-dir*
    (fn [dir]
      (let [p (write! dir "g.edn" "{:nodes {:a {}}}")]
        (write! dir "g-next.edn" "{:nodes {:a {}} :edges {[:a :zz] {}}}")
        (serve! p "next")
        (let [ws (get (api-errors) "warnings")]
          (is (= 1 (count ws)))
          (is (clojure.string/starts-with? (first ws) "g-next.edn: ")))))))

(deftest api-errors-serializes-only-its-reply
  ;; the graph payload stays a map: /api/errors never writes it as JSON
  ;; to read the error and warnings back out of it
  (with-log-dir*
    (fn [d]
      (log/init! {:dir d :debug true :header "hdr"})
      (with-temp-dir*
        (fn [dir]
          (serve! (write! dir "g.edn" (str "{:nodes {" (apply str (for [i (range 2000)] (str ":n" i " {:name \"node " i "\"} "))) "}"
                                           " :edges {[:n0 :zz] {}}}")))
          (let [parsed (atom 0)
                written (atom [])
                parse json/parse-string
                gen json/generate-string]
            (with-redefs [json/parse-string (fn [& args] (swap! parsed inc) (apply parse args))
                          json/generate-string (fn [& args] (let [s (apply gen args)] (swap! written conj (count s)) s))]
              (let [body (:body (serve/handler {:uri "/api/errors"}))]
                (is (= 1 (count (get (parse body) "warnings"))))))
            (is (= 0 @parsed))
            (is (< (reduce + @written) 1000) (str "wrote " @written))))))))

(deftest api-errors-parse-error-is-logged-under-its-own-route
  (with-log-dir*
    (fn [d]
      (let [run (log/init! {:dir d :debug true :header "hdr"})
            g (java.io.File/createTempFile "serve-test" ".edn")]
        (.deleteOnExit g)
        (spit g "{:nodes {:a {}")
        (serve! (str g))
        (api-errors)
        (let [line (->> (slurp run) clojure.string/split-lines (filter #(re-find #" error " %)) first)]
          (is (some? line))
          (is (re-find #"\"route\":\"/api/errors\"" line) line))))))

(deftest bb-serve-finds-its-frontend-from-any-working-directory
  (let [tmp (babashka.fs/create-temp-dir {:prefix "serve-cwd"})
        port (proc-util/free-port)
        proc (proc-util/start ["bb" "--config" (str proc-util/repo-root "/bb.edn") "-m" "serve"
                               (str proc-util/repo-root "/examples/demo.edn") "--port" (str port)]
                              :dir tmp :env {"SIMPLEVIZ_HOME" (str (babashka.fs/path tmp "home"))})]
    (try
      (let [[_ url] (proc-util/await-line proc #"^simpleviz: serving .* at (http://localhost:\d+/\S+)$" 30000)]
        (is (some? url))
        (is (str/includes? (slurp (str url "/")) "<html")))
      (finally
        ;; its home is in tmp: let its shutdown hook finish first
        (proc-util/stop proc)
        (babashka.fs/delete-tree tmp)))))

(deftest version-comes-from-the-classpath
  ;; the tarball layout: server/ plus the install root on the classpath,
  ;; VERSION in that root; run from an empty folder, so the cwd has no
  ;; VERSION to help
  (let [home (babashka.fs/create-temp-dir {:prefix "serve-version"})
        elsewhere (babashka.fs/path home "elsewhere")]
    (try
      (babashka.fs/create-dirs elsewhere)
      ;; bb refuses absolute :paths, so the install gets its own server/
      (babashka.fs/copy-tree (str proc-util/repo-root "/server") (babashka.fs/path home "server"))
      (spit (str (babashka.fs/path home "VERSION")) "v1.2.3\n")
      (spit (str (babashka.fs/path home "bb.edn"))
            (pr-str {:paths ["server" "."]
                     :deps (:deps (edn/read-string (slurp "bb.edn")))}))
      (let [res (p/shell {:out :string :err :string :continue true :dir (str elsewhere)}
                         "bb" "--config" (str (babashka.fs/path home "bb.edn"))
                         "-e" "(require 'serve) (println (serve/version))")]
        (is (= "v1.2.3" (str/trim (:out res))) (:err res)))
      (finally (babashka.fs/delete-tree home)))))

(deftest static-files-refuse-dot-dot-and-directories
  (is (= 200 (:status (serve/handler {:uri "/style.css"}))))
  (is (= "text/css; charset=utf-8"
         (get-in (serve/handler {:uri "/style.css"}) [:headers "Content-Type"])))
  ;; "." is on the classpath, so public/../bb.edn would resolve without the guard
  (is (= 404 (:status (serve/handler {:uri "/../bb.edn"}))))
  (is (= 404 (:status (serve/handler {:uri "/vendor"}))))
  (is (= 404 (:status (serve/handler {:uri "/vendor/"})))))

(deftest graph-json-carries-the-resolved-theme
  (let [out (json/parse-string (serve/graph-json "{:theme {:base :nord :accent \"#b58900\"} :nodes {:a {}}}"))]
    (is (= "#2e3440" (get-in out ["theme" "bg"])))
    (is (= "#b58900" (get-in out ["theme" "accent"])))
    (is (= 72 (get-in out ["theme" "node-lightness"])))))

;; --- pairs on /api/graph (Task 3) --------------------------------------

(defn- pair-folder!
  "A served folder: overview.edn pairs to views/deploy.edn#api-svc and to
  a missing id; views/deploy.edn has api-svc; runtime.edn pairs into
  deploy; a dot-folder and node_modules hold pairs that must be ignored."
  []
  (let [dir (babashka.fs/create-temp-dir {:prefix "pairs-test"})
        w (fn [rel text] (let [f (babashka.fs/file dir rel)] (babashka.fs/create-dirs (babashka.fs/parent f)) (spit f text)))]
    (w "overview.edn" "{:nodes {:api {:name \"API\" :pair [\"views/deploy.edn#api-svc\" \"views/deploy.edn#nope\"]}}}")
    (w "views/deploy.edn" "{:nodes {:api-svc {}}}")
    (w "runtime.edn" "{:boxes {:rt {:components #{} :pair \"views/deploy.edn#api-svc\"}}}")
    (w ".hidden/x.edn" "{:nodes {:h {:pair \"views/deploy.edn#api-svc\"}}}")
    (w "node_modules/y.edn" "{:nodes {:m {:pair \"views/deploy.edn#api-svc\"}}}")
    (str dir)))

(deftest graph-payload-carries-outgoing-pairs-and-their-warnings
  (let [dir (pair-folder!)]
    (try
      (serve! (str dir "/overview.edn"))
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))
            ps (get-in out ["nodes" "api" "pairs"])]
        (is (= [{"dir" "out" "file" "views/deploy.edn" "id" "api-svc" "kind" "node"
                 "raw" "views/deploy.edn#api-svc"}]
               (filterv #(nil? (get % "problem")) ps)))
        (is (= "no node or box nope in views/deploy.edn" (get (second ps) "problem")))
        (is (= ["node \"api\": pair \"views/deploy.edn#nope\": no node or box nope in views/deploy.edn"]
               (get out "warnings"))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest graph-payload-carries-incoming-pairs-from-the-folder
  (let [dir (pair-folder!)]
    (try
      (serve! (str dir "/overview.edn"))
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=views/deploy.edn"})))]
        (is (= #{{"dir" "in" "file" "overview.edn" "id" "api" "kind" "node"}
                 {"dir" "in" "file" "runtime.edn" "id" "rt" "kind" "box"}}
               (set (get-in out ["nodes" "api-svc" "pairs"])))
            "dot-folders and node_modules are not scanned"))
      (finally (babashka.fs/delete-tree dir)))))

(deftest a-changed-target-file-is-read-again
  (let [dir (pair-folder!)]
    (try
      (serve! (str dir "/overview.edn"))
      (serve/handler {:uri "/api/graph"})
      (let [f (babashka.fs/file dir "views/deploy.edn")]
        (spit f "{:nodes {:renamed {}}}")
        (.setLastModified f (+ 2000 (.lastModified f))))
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
        (is (some #(str/includes? % "no node or box api-svc in views/deploy.edn") (get out "warnings"))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest a-pair-into-a-file-that-does-not-parse-warns
  (let [dir (pair-folder!)]
    (try
      (spit (babashka.fs/file dir "broken.edn") "{:nodes {:a {}")
      (spit (babashka.fs/file dir "overview.edn") "{:nodes {:api {:pair \"broken.edn#a\"}}}")
      (serve! (str dir "/overview.edn"))
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
        (is (= ["node \"api\": pair \"broken.edn#a\": broken.edn does not parse"] (get out "warnings"))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest compare-payload-carries-pairs-of-the-shown-side
  (let [dir (pair-folder!)]
    (try
      (spit (babashka.fs/file dir "overview-next.edn") "{:nodes {:api {:pair \"views/deploy.edn#api-svc\"} :new {}}}")
      (serve! (str dir "/overview.edn") "next")
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
        (is (= ["views/deploy.edn"] (mapv #(get % "file") (get-in out ["nodes" "api" "pairs"]))))
        (is (some #(str/starts-with? % "overview.edn: node \"api\": pair \"views/deploy.edn#nope\"")
                  (get out "warnings"))
            "the old side's broken pair warns under its file name"))
      (finally (babashka.fs/delete-tree dir)))))

;; --- final review fixes ------------------------------------------------

(deftest the-folder-scan-does-not-follow-a-directory-symlink-loop
  (let [dir (pair-folder!)]
    (try
      (babashka.fs/create-dirs (babashka.fs/file dir "a"))
      (when (try (symlink! (str dir) "a/loop" "..") true
                 (catch Exception _ false))
        (serve! (str dir "/overview.edn"))
        (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=views/deploy.edn"})))]
          (is (nil? (get out "error")))
          (is (= [{"dir" "in" "file" "overview.edn" "id" "api" "kind" "node"}
                  {"dir" "in" "file" "runtime.edn" "id" "rt" "kind" "box"}]
                 (get-in out ["nodes" "api-svc" "pairs"]))
              "each real file is indexed once, none through a/loop")
          (is (= ["overview.edn" "runtime.edn" "views/deploy.edn"]
                 (#'serve/scan-edn @serve/root-dir nil))
              "the walk neither follows a/loop nor enters .hidden or node_modules")))
      (finally (babashka.fs/delete-tree dir)))))

(deftest compare-mode-checks-the-new-sides-pairs-against-the-forks
  (let [dir (babashka.fs/create-temp-dir {:prefix "pairs-test"})
        w (fn [rel text] (let [f (babashka.fs/file dir rel)] (babashka.fs/create-dirs (babashka.fs/parent f)) (spit f text)))]
    (try
      (w "overview.edn" "{:nodes {:api {:pair \"views/deploy.edn#api-svc\"}}}")
      (w "overview-next.edn" "{:nodes {:api {:pair \"views/deploy.edn#api-service\"}}}")
      (w "views/deploy.edn" "{:nodes {:api-svc {}}}")
      (w "views/deploy-next.edn" "{:nodes {:api-service {}}}")
      (serve! (str dir "/overview.edn") "next")
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))
            ps (get-in out ["nodes" "api" "pairs"])]
        (is (= [{"dir" "out" "file" "views/deploy.edn" "id" "api-service" "kind" "node"
                 "raw" "views/deploy.edn#api-service"}]
               ps)
            "the new side's pair resolves in deploy-next.edn, named by the original")
        (is (not-any? #(str/includes? % "api-service") (get out "warnings")))
        (is (not-any? #(str/includes? % "api-svc") (get out "warnings"))
            "the old side's pair reads the original, which has api-svc"))
      (finally (babashka.fs/delete-tree dir)))))

(deftest a-same-second-rewrite-of-a-target-is-read-again
  (let [dir (pair-folder!)]
    (try
      (serve! (str dir "/overview.edn"))
      (serve/handler {:uri "/api/graph"})
      (let [f (babashka.fs/file dir "views/deploy.edn")
            mtime (.lastModified f)]
        (spit f "{:nodes {:renamed-longer {}}}")
        (.setLastModified f mtime))
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph"})))]
        (is (some #(str/includes? % "no node or box api-svc in views/deploy.edn") (get out "warnings"))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest api-errors-reports-a-broken-pair
  (let [dir (pair-folder!)]
    (try
      (serve! (str dir "/overview.edn"))
      (is (= {"error" nil
              "warnings" ["node \"api\": pair \"views/deploy.edn#nope\": no node or box nope in views/deploy.edn"]}
             (api-errors)))
      (finally (babashka.fs/delete-tree dir)))))

(deftest a-pair-declared-only-in-a-fork-is-not-incoming
  (let [dir (pair-folder!)]
    (try
      (spit (babashka.fs/file dir "runtime-next.edn") "{:nodes {:only-fork {:pair \"views/deploy.edn#api-svc\"}}}")
      (serve! (str dir "/overview.edn") "next")
      (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=views/deploy.edn"})))]
        (is (not-any? #(= "runtime-next.edn" (get % "file")) (get-in out ["nodes" "api-svc" "pairs"])))
        (is (some #(= "runtime.edn" (get % "file")) (get-in out ["nodes" "api-svc" "pairs"]))))
      (finally (babashka.fs/delete-tree dir)))))

(deftest resolve-path-takes-the-allowed-extensions
  (with-temp-dir*
    (fn [dir]
      (write! dir "docs/a.md" "# A")
      (is (= (.getCanonicalFile (java.io.File. dir "docs/a.md"))
             (serve/resolve-path dir "docs/a.md" true #{"md"})))
      (is (= (.getCanonicalFile (java.io.File. dir "docs/A.MD"))
             (serve/resolve-path dir "docs/A.MD" false #{"md"})) "extension is case-insensitive")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"x\.edn is not an \.md file"
                            (serve/resolve-path dir "x.edn" false #{"md"})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not an \.edn, \.png or \.svg file"
                            (serve/resolve-path dir "docs/a.md" false))))))

(deftest api-lock-accepts-a-doc-path
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (is (= [200 {"ok" true "ttl" 60}] (lock-resp "/api/lock" {:owner "agent" :path "docs/new.md"})))
      (is (= [409 {"error" "locked by agent" "owner" "agent"}]
             (lock-resp "/api/lock" {:owner "other" :path "docs/new.md"})))
      (is (= 400 (first (lock-resp "/api/lock" {:owner "agent" :path "notes.txt"})))))))

;; --- docs (:md-ref) -----------------------------------------------------

(defn- text-get [path]
  (json/parse-string
   (:body (serve/handler {:uri "/api/text" :request-method :get
                          :query-string (str "path=" (java.net.URLEncoder/encode path "UTF-8"))}))))

(defn- text-save [body & [opts]]
  (let [resp (serve/handler (assoc (edit-req body opts) :uri "/api/text/save"))]
    [(:status resp) (json/parse-string (:body resp))]))

(defn- sha1 [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-1") (.getBytes s "UTF-8"))]
    (apply str (map (fn [b] (format "%02x" (bit-and b 0xff))) d))))

(deftest api-text-reads-a-doc
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a {:md-ref \"docs/a.md\"}}}"))
      (write! dir "docs/a.md" "# A\r\nbody\n")
      (is (= {"text" "# A\r\nbody\n" "version" (sha1 "# A\r\nbody\n") "exists" true}
             (text-get "docs/a.md")))
      (is (= {"text" "" "version" nil "exists" false} (text-get "docs/missing.md"))))))

(deftest api-text-refusals
  (with-temp-dir*
    (fn [outer]
      (let [dir (java.io.File. outer "served")]
        (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
        (write! outer "secret.md" "secret")
        (is (re-find #"leaves the served folder" (get (text-get "../secret.md") "error")))
        (is (re-find #"absolute" (get (text-get (.getPath (java.io.File. outer "secret.md"))) "error")))
        (is (re-find #"is not an \.md file" (get (text-get "g.edn") "error")))
        (symlink! dir "link.md" (.getPath (java.io.File. outer "secret.md")))
        (is (re-find #"leaves the served folder" (get (text-get "link.md") "error")))
        (write! dir "big.md" (apply str (repeat (inc (* 1024 1024)) "x")))
        (is (re-find #"over 1 MiB" (get (text-get "big.md") "error")))
        (is (= "path required" (get (json/parse-string (:body (serve/handler {:uri "/api/text"}))) "error")))))))

(deftest api-text-save-creates-updates-and-keeps-crlf
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (is (= [200 {"version" (sha1 "new\n")}] (text-save {:path "deep/er/n.md" :text "new\n" :base nil})))
      (is (= "new\n" (slurp (java.io.File. dir "deep/er/n.md"))))
      (is (= [200 {"version" (sha1 "a\r\nb\r\n")}]
             (text-save {:path "deep/er/n.md" :text "a\r\nb\r\n" :base (sha1 "new\n")})))
      (is (= "a\r\nb\r\n" (slurp (java.io.File. dir "deep/er/n.md"))))
      (is (empty? (filter (fn [n] (str/includes? n ".simpleviz-tmp")) (.list (java.io.File. dir "deep/er"))))
          "no temp file left behind"))))

(deftest api-text-save-keeps-the-file-mode
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (let [p (.toPath (java.io.File. (write! dir "a.md" "x")))
            mode (java.nio.file.attribute.PosixFilePermissions/fromString "rw-rw-r--")]
        (java.nio.file.Files/setPosixFilePermissions p mode)
        (text-save {:path "a.md" :text "y" :base (sha1 "x")})
        (is (= mode (java.nio.file.Files/getPosixFilePermissions p (make-array java.nio.file.LinkOption 0))))))))

(deftest api-text-save-refuses-a-stale-base
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (write! dir "a.md" "disk")
      (is (= [409 {"error" "changed on disk" "text" "disk" "version" (sha1 "disk") "exists" true}]
             (text-save {:path "a.md" :text "mine" :base (sha1 "older")})))
      (is (= "disk" (slurp (java.io.File. dir "a.md"))))
      ;; it appeared since the panel opened it as a new file
      (is (= 409 (first (text-save {:path "a.md" :text "mine" :base nil}))))
      ;; it vanished since the panel loaded it
      (is (= [409 {"error" "changed on disk" "text" "" "version" nil "exists" false}]
             (text-save {:path "gone.md" :text "mine" :base (sha1 "x")})))
      (is (not (.exists (java.io.File. dir "gone.md")))))))

(deftest api-text-save-respects-locks-and-guards
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (write! dir "a.md" "disk")
      (lock-resp "/api/lock" {:owner "agent" :path "a.md"})
      (is (= [409 {"error" "locked by agent"}] (text-save {:path "a.md" :text "mine" :base (sha1 "disk")})))
      (is (= "disk" (slurp (java.io.File. dir "a.md"))))
      (lock-resp "/api/unlock" {:owner "agent" :path "a.md"})
      (is (= 403 (:status (serve/handler (assoc (edit-req {:path "a.md" :text "x" :base (sha1 "disk")}
                                                          {:headers {"origin" "http://evil.example"}})
                                                :uri "/api/text/save")))))
      (is (= 415 (:status (serve/handler (assoc (edit-req {:path "a.md" :text "x" :base (sha1 "disk")}
                                                          {:headers {"content-type" nil}})
                                                :uri "/api/text/save")))))
      (is (= 405 (:status (serve/handler {:uri "/api/text/save" :request-method :get}))))
      (is (= 400 (first (text-save {:path "../x.md" :text "x" :base nil}))))
      (is (= 400 (first (text-save {:path "x.txt" :text "x" :base nil}))))
      (is (= 400 (first (text-save {:path "a.md" :text 3 :base (sha1 "disk")}))))
      (is (= 400 (first (text-save {:path "a.md" :text (apply str (repeat (inc (* 1024 1024)) "x")) :base (sha1 "disk")}))))
      (is (= "disk" (slurp (java.io.File. dir "a.md")))))))

(deftest api-text-save-cannot-leave-through-a-dangling-folder-link
  (with-temp-dir*
    (fn [outer]
      (let [dir (java.io.File. outer "served")
            outside (java.io.File. outer "outside")]
        (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
        (.mkdirs outside)
        ;; docs -> ../outside/new (missing): mkdirs/write must not follow it out
        (symlink! dir "docs" (.getPath (java.io.File. outside "new")))
        (is (= 400 (first (text-save {:path "docs/a.md" :text "x" :base nil}))))
        (is (empty? (.list outside)))))))

(deftest api-text-save-is-read-only-for-an-export
  (with-temp-dir*
    (fn [dir]
      (let [png (write! dir "g.png" (png-bytes* [(itxt* "simpleviz-edn" "{:nodes {:a nil}}")]))]
        (serve! png)
        (is (= [400 {"error" "PNG and SVG sources are read-only"}]
               (text-save {:path "a.md" :text "x" :base nil})))
        (is (not (.exists (java.io.File. dir "a.md"))))))))

(deftest api-text-refuses-a-doc-that-is-not-utf-8
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      ;; "ä" in Windows-1252: decoding it as UTF-8 would turn it into U+FFFD
      ;; and the first save would write that over the original byte
      (write! dir "latin.md" (byte-array (map unchecked-byte [0x61 0xE4 0x0A])))
      (is (re-find #"latin\.md is not UTF-8" (get (text-get "latin.md") "error")))
      (is (= 400 (first (text-save {:path "latin.md" :text "a\n" :base nil}))))
      (is (= [0x61 0xE4 0x0A] (map (fn [b] (bit-and b 0xff))
                                   (java.nio.file.Files/readAllBytes (.toPath (java.io.File. dir "latin.md")))))))))

;; --- md pages ---------------------------------------------------------

(defn- errors-of [& [query]]
  (json/parse-string (:body (serve/handler {:uri "/api/errors" :query-string query}))))

(deftest parse-args-refuses-a-suffix-with-an-md-root
  (is (clojure.string/includes? (:error (serve/parse-args ["notes.md" "next"]))
                                "compare mode needs a graph file (.edn, .png or .svg)"))
  (is (= {:file "notes.md" :suffix nil :port 7373 :debug false} (serve/parse-args ["notes.md"]))))

(deftest startup-check-reads-an-md-root
  (with-temp-dir*
    (fn [dir]
      (let [ok (write! dir "notes.md" "# N\n")
            big (write! dir "big.md" (apply str (repeat (inc (* 1024 1024)) "x")))
            bad (write! dir "bad.md" (byte-array [(unchecked-byte 0xff)]))]
        (serve! ok)
        (is (nil? (serve/startup-check! ok)))
        (serve! big)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"over 1 MiB" (serve/startup-check! big)))
        (serve! bad)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not UTF-8" (serve/startup-check! bad)))
        (is (:startup-check (try (serve/startup-check! bad) (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        (let [missing (.getPath (java.io.File. dir "missing.md"))]
          (serve! missing)
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no such file" (serve/startup-check! missing)))
          (is (:startup-check (try (serve/startup-check! missing) (catch clojure.lang.ExceptionInfo e (ex-data e))))))))))

(deftest api-root-names-the-root-file
  (with-temp-dir*
    (fn [dir]
      (let [d (.getCanonicalPath dir)
            root #(json/parse-string (:body (serve/handler {:uri "/api/root"})))]
        (serve! (write! dir "notes.md" "# N"))
        (is (= {"path" "notes.md" "dir" d} (root)))
        (serve! (write! dir "g.edn" "{:nodes {}}"))
        (is (= {"path" "g.edn" "dir" d} (root)))))))

(deftest a-cross-origin-read-gets-no-cors-header
  ;; no response allows another origin, so a page there can't read the
  ;; served files or /api/root's absolute folder
  (serve! (temp-edn "{:nodes {:a {}}}"))
  (doseq [uri ["/api/root" "/api/graph" "/"]]
    (let [resp (serve/handler {:uri uri :headers {"origin" "http://evil.example"}})]
      (is (= 200 (:status resp)) uri)
      (is (not-any? #(str/starts-with? (str/lower-case (name %)) "access-control-")
                    (keys (:headers resp)))
          uri))))

(deftest api-errors-reports-an-md-files-broken-links
  (with-temp-dir*
    (fn [outer]
      (let [dir (java.io.File. outer "served")]
        (serve! (write! dir "notes.md" "[a](a.edn) [m](sub/missing.md)\n[x](../out.md) [w](http://x.md)\n"))
        (write! dir "a.edn" "{:nodes {}}")
        (write! dir "sub/x.md" "[up](../a.edn) [no](nope.edn)\n[r][d]\n\n[d]: gone.png\n")
        (is (= {"error" nil "warnings" ["line 1: sub/missing.md not found"
                                        "line 2: ../out.md leaves the served folder"]}
               (errors-of)))
        (is (= {"error" nil "warnings" ["line 1: nope.edn not found" "line 4: gone.png not found"]}
               (errors-of "file=sub%2Fx.md")))
        (is (= "no such file: sub/none.md" (get (errors-of "file=sub%2Fnone.md") "error")))
        (write! dir "talk.md" "??? q\n- [x] a\n")
        (is (= {"error" nil "warnings" ["line 1: ??? q takes 2 to 4 choices, - [ ] lines; it has 1"]}
               (errors-of "file=talk.md")))))))

(deftest api-errors-reports-a-link-to-an-element-not-there
  (with-temp-dir*
    (fn [dir]
      (write! dir "sub/g.edn" "{:nodes {:web {} :api {}} :boxes {:core {:components #{:api}}} :edges {[:web :api] {:direction :<-}}}")
      (write! dir "sub/g-next.edn" "{:nodes {:web {} :cache {}}}")
      (write! dir "broken.edn" "{:nodes")
      (write! dir "plain.svg" "<svg xmlns='http://www.w3.org/2000/svg'/>")
      (serve! (write! dir "notes.md" (str "[a](sub/g.edn#api) [b](sub/g.edn#core) [c](sub/g.edn#web,api) [d](sub/g.edn#api,web)\n"
                                          "[no](sub/g.edn#nope)\n[edge](sub/g.edn#web,core)\n"
                                          ;; either side of a comparison has it
                                          "[f](sub/g.edn?compare=next#cache) [g](sub/g.edn?compare=next#api)\n"
                                          ;; their own check says what is wrong with them, or no graph at all
                                          "[h](broken.edn#x) [i](plain.svg#x) [j](notes.md#x)\n")))
      (is (= {"error" nil "warnings" ["line 2: sub/g.edn has no node, box or edge nope"
                                      "line 3: sub/g.edn has no node, box or edge web,core"]}
             (errors-of))))))

(deftest graph-routes-stay-graph-only-for-md
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {}}"))
      (write! dir "notes.md" "# N")
      (is (clojure.string/includes?
           (get (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=notes.md"}))) "error")
           "not an .edn, .png or .svg")))))

(deftest api-text-reads-a-non-ascii-path
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "notes.md" "[u](über.md) [s](my%20file.md)"))
      (write! dir "über.md" "ü")
      (write! dir "my file.md" "s")
      (is (= "ü" (get (text-get "über.md") "text")))
      (is (= "s" (get (text-get "my file.md") "text"))))))

;; --- answers to a deck's questions ------------------------------------

(defn- answers-get [path]
  (json/parse-string
   (:body (serve/handler {:uri "/api/answers" :request-method :get
                          :query-string (str "path=" (java.net.URLEncoder/encode path "UTF-8"))}))))

(defn- answers-post [body & [opts]]
  (let [r (serve/handler (assoc (edit-req body opts) :uri "/api/answers"))]
    [(:status r) (json/parse-string (:body r))]))

(deftest api-answers-writes-each-answer-beside-the-deck
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" "{:nodes {:a nil}}"))
      (write! dir "deep/talk.md" "?? storage")
      (is (= {"answers" {}} (answers-get "deep/talk.md")))
      (is (= [200 {"answers" {"storage" {"answer" "Redis" "num" 1}}}]
             (answers-post {:path "deep/talk.md" :id "storage" :answer "Redis" :num 1})))
      (answers-post {:path "deep/talk.md" :id "entry" :answer "gateway" :num 0})
      ;; a ?? answer changes
      (answers-post {:path "deep/talk.md" :id "storage" :answer "Postgres" :num 2})
      (let [f (java.io.File. dir "deep/talk.answers.edn")]
        (is (= {"entry" {:answer "gateway" :num 0} "storage" {:answer "Postgres" :num 2}}
               (edn/read-string (slurp f))))
        (is (empty? (filter (fn [n] (str/includes? n ".simpleviz-tmp")) (.list (.getParentFile f))))))
      (is (= {"answers" {"entry" {"answer" "gateway" "num" 0} "storage" {"answer" "Postgres" "num" 2}}}
             (answers-get "deep/talk.md")))
      (write! dir "Big.MD" "x")
      (answers-post {:path "Big.MD" :id "q" :answer "a" :num 0})
      (is (.isFile (java.io.File. dir "Big.answers.edn"))))))

(deftest api-answers-reads-what-an-agent-wrote
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "talk.md" "x"))
      (write! dir "talk.answers.edn" "{:storage {:answer \"Redis\" :num 1} \"odd\" 3 \"half\" {:answer \"a\"}}")
      (is (= {"answers" {"storage" {"answer" "Redis" "num" 1}}} (answers-get "talk.md")))
      ;; a write keeps what it does not understand
      (answers-post {:path "talk.md" :id "entry" :answer "auth" :num 1})
      (is (= {:storage {:answer "Redis" :num 1} "odd" 3 "half" {:answer "a"} "entry" {:answer "auth" :num 1}}
             (edn/read-string (slurp (java.io.File. dir "talk.answers.edn"))))))))

(deftest api-answers-replaces-a-keyword-name-with-the-new-answer
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "talk.md" "x"))
      ;; past 8 entries the map is a hash map: its order must not matter
      (write! dir "talk.answers.edn"
              (pr-str (into {:storage {:answer "old" :num 0}}
                            (map (fn [i] [(str "q" i) {:answer "a" :num 0}]) (range 9)))))
      (is (= {"answer" "new" "num" 1}
             (get-in (second (answers-post {:path "talk.md" :id "storage" :answer "new" :num 1}))
                     ["answers" "storage"])))
      (let [m (edn/read-string (slurp (java.io.File. dir "talk.answers.edn")))]
        (is (not (contains? m :storage)))
        (is (= {:answer "new" :num 1} (get m "storage")))))))

(deftest api-answers-never-overwrites-a-file-it-cannot-read
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "talk.md" "x"))
      (write! dir "talk.answers.edn" "{:oops")
      (is (re-find #"talk.answers.edn does not parse" (get (answers-get "talk.md") "error")))
      (is (= 409 (first (answers-post {:path "talk.md" :id "q" :answer "a" :num 0}))))
      (is (= "{:oops" (slurp (java.io.File. dir "talk.answers.edn"))))
      ;; more after the map, or bytes that are no UTF-8: a write would lose them
      (write! dir "talk.answers.edn" "{\"a\" {:answer \"x\" :num 0}} {\"b\" 1}")
      (is (re-find #"content after the map" (get (answers-get "talk.md") "error")))
      (is (= 409 (first (answers-post {:path "talk.md" :id "q" :answer "a" :num 0}))))
      (write! dir "talk.answers.edn" (byte-array (map unchecked-byte [123 34 228 34 32 49 125])))
      (is (re-find #"is not UTF-8" (get (answers-get "talk.md") "error")))
      (is (= 409 (first (answers-post {:path "talk.md" :id "q" :answer "a" :num 0}))))
      (write! dir "talk.answers.edn" "[1 2]")
      (is (re-find #"is not a map" (get (answers-get "talk.md") "error")))
      (is (= 409 (first (answers-post {:path "talk.md" :id "q" :answer "a" :num 0})))))))

(deftest api-answers-refusals
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "talk.md" "x"))
      (doseq [bad [{:path "../talk.md" :id "q" :answer "a" :num 0}
                   {:path "g.edn" :id "q" :answer "a" :num 0}
                   {:path "missing.md" :id "q" :answer "a" :num 0}
                   {:path "talk.md" :id "" :answer "a" :num 0}
                   {:path "talk.md" :id 3 :answer "a" :num 0}
                   {:path "talk.md" :id "q" :answer 3 :num 0}
                   {:path "talk.md" :id "q" :answer "a" :num -1}
                   {:path "talk.md" :id "q" :answer "a" :num 1.5}
                   {:path "talk.md" :id "q" :answer "a"}]]
        (is (= 400 (first (answers-post bad))) (pr-str bad)))
      (is (re-find #"no such file" (get (answers-get "missing.md") "error")))
      (is (= 403 (:status (serve/handler (assoc (edit-req {:path "talk.md" :id "q" :answer "a" :num 0}
                                                          {:headers {"origin" "http://evil.example"}})
                                                :uri "/api/answers")))))
      (is (= 415 (:status (serve/handler (assoc (edit-req {:path "talk.md" :id "q" :answer "a" :num 0}
                                                          {:headers {"content-type" nil}})
                                                :uri "/api/answers")))))
      (is (not (.exists (java.io.File. dir "talk.answers.edn")))))))

(deftest api-answers-is-read-only-for-an-export
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.png" (png-bytes* [(itxt* "simpleviz-edn" "{:nodes {:a nil}}")])))
      (write! dir "talk.md" "x")
      (is (= [400 {"error" "PNG and SVG sources are read-only"}]
             (answers-post {:path "talk.md" :id "q" :answer "a" :num 0})))
      (is (not (.exists (java.io.File. dir "talk.answers.edn")))))))

(defn- prefs-post [body & [opts]]
  (let [r (serve/handler (assoc (edit-req body opts) :uri "/api/prefs"))]
    [(:status r) (try (json/parse-string (:body r)) (catch Exception _ (:body r)))]))

(defn- prefs-get []
  (json/parse-string (:body (serve/handler {:uri "/api/prefs" :request-method :get}))))

(deftest prefs-are-kept-in-one-file-for-every-port
  (with-temp-dir*
    (fn [dir]
      (let [f (java.io.File. dir "prefs.edn")]
        (with-redefs [serve/prefs-file (constantly f)]
          (try
            (reset! serve/prefs-on true)
            (is (= {} (prefs-get)) "nothing stored yet")
            (is (= [200 {"theme" "dark"}] (prefs-post {:theme "dark"})))
            (is (= [200 {"theme" "dark" "vi" "on"}] (prefs-post {:vi "on"}))
                "a save merges")
            (is (= {:theme "dark" :vi "on"} (edn/read-string (slurp f))))
            (is (= [200 {"vi" "on"}] (prefs-post {:theme ""})) "\"\" forgets")
            (is (= [200 {}] (prefs-post {:vi nil})) "so does null")
            (is (= 400 (first (prefs-post {:theme "neon"}))))
            (is (= 400 (first (prefs-post {:font "serif"}))))
            (is (= 400 (first (prefs-post {:vi "emacs"}))))
            (is (= 400 (first (prefs-post {:layout "tiled"}))) "the layout choice is gone")
            (is (= 400 (first (prefs-post [1]))))
            (is (= 403 (first (prefs-post {:theme "dark"} {:headers {"origin" "http://evil.example"}}))))
            (is (= {} (prefs-get)) "a refused save stores nothing")
            (spit f "{:theme \"neon\" :layout \"tiled\" :vi \"on\" :x 1}")
            (is (= {"vi" "on"} (prefs-get)) "a hand-edited file, or one from before layouts went: the valid choices")
            (spit f "{:theme")
            (is (= {} (prefs-get)) "an unreadable file: none")
            (reset! serve/prefs-on false)
            (spit f "{:theme \"dark\"}")
            (is (= {} (prefs-get)) "off (an export): the defaults")
            (is (= [200 {}] (prefs-post {:theme "nord"})))
            (is (= "{:theme \"dark\"}" (slurp f)) "and nothing written")
            (finally (reset! serve/prefs-on false))))))))

(defn- body-bytes [resp]
  (with-open [in (clojure.java.io/input-stream (:body resp))]
    (vec (.readAllBytes in))))

(deftest api-file-serves-an-image-of-the-served-folder
  ;; a presentation's `>> photo.jpg` shows it as a picture
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "deck.md" "# deck"))
      (write! dir "img/photo.jpg" (byte-array [1 2 3]))
      (let [resp (serve/handler {:uri "/api/file" :query-string "path=img%2Fphoto.jpg"})]
        (is (= 200 (:status resp)))
        (is (= "image/jpeg" (get-in resp [:headers "Content-Type"])))
        (is (= [1 2 3] (body-bytes resp)))
        ;; an SVG opened on its own must not run script on this origin
        (is (str/includes? (get-in resp [:headers "Content-Security-Policy"]) "sandbox"))))))

(deftest api-file-refuses-what-is-no-image-below-the-folder
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "sub/deck.md" "# deck"))
      (write! dir "secret.jpg" (byte-array [1]))
      (write! dir "sub/g.edn" "{:nodes {}}")
      (doseq [[q why] [["path=g.edn" "is not"]
                       ["path=..%2Fsecret.jpg" "leaves the served folder"]
                       ["path=nope.png" "no such file"]
                       ["" "path required"]]]
        (let [resp (serve/handler {:uri "/api/file" :query-string q})]
          (is (= 404 (:status resp)) q)
          (is (str/includes? (str (:body resp)) why) q))))))

(deftest api-graph-says-when-a-png-is-a-plain-image
  ;; so a presentation shows it as a picture rather than an error
  (serve! "test/fixtures/plain-1x1.png")
  (is (= true (get (json/parse-string (:body (serve/handler {:uri "/api/graph"}))) "image"))))

(deftest api-graph-a-png-with-edn-is-no-plain-image
  (serve! "test/fixtures/embedded.png")
  (is (not (contains? (json/parse-string (:body (serve/handler {:uri "/api/graph"}))) "image"))))

(deftest a-request-for-another-host-is-refused
  ;; DNS rebinding: a page whose name resolves to 127.0.0.1 reaches the
  ;; server as its own origin, and sends that name as Host
  (serve! (temp-edn "{:nodes {:a {}}}"))
  (doseq [h ["evil.example:7373" "evil.example" "127.0.0.1.evil.example:7373" "localhost.evil.example"]]
    (is (= 403 (:status (serve/handler {:uri "/api/root" :headers {"host" h}}))) h))
  (is (= 403 (:status (serve/handler {:uri "/" :headers {"host" "evil.example:7373"}})))
      "the page itself too")
  ;; this machine by any of its loopback names, on any port (a tunnel may
  ;; forward another); no Host at all is a non-browser client
  (doseq [h ["localhost:7373" "127.0.0.1:7373" "LOCALHOST:7380" "localhost" "[::1]:7373" nil]]
    (is (= 200 (:status (serve/handler (cond-> {:uri "/api/root"} h (assoc :headers {"host" h}))))) (str h))))

;; ---- a request's own compare (an md link's ?compare=<suffix>) ----

(defn- compare-tree!
  "The suffix tree, served without a suffix."
  [dir]
  (suffix-tree! dir)
  (serve! (.getPath (java.io.File. dir "root.edn"))))

(defn- graph-at [qs]
  (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string qs}))))

(deftest a-request-compares-under-its-own-suffix
  (with-temp-dir*
    (fn [dir]
      (compare-tree! dir)
      (let [sub (graph-at "file=sub%2Fapi.edn&compare=next")
            plain (graph-at "file=sub%2Fapi.edn")]
        (is (= {"old" "sub/api.edn" "new" "sub/api-next.edn"} (get sub "compare")))
        (is (= "added" (get-in sub ["nodes" "h2" "diff"])))
        (is (nil? (get plain "compare")) "the same file without compare stays plain")
        ;; the root, too — and a missing fork is lenient under a request's compare
        (is (= "added" (get-in (graph-at "compare=next") ["nodes" "added" "diff"])))
        (is (nil? (get (graph-at "compare=nope") "error")))
        (is (= {"old" "lone.edn" "new" "lone-nope.edn"} (get (graph-at "file=lone.edn&compare=nope") "compare")))
        (is (= "no such file: nowhere.edn" (get (graph-at "file=nowhere.edn&compare=next") "error")))
        (is (= "sub/api-next.edn is the fork of sub/api.edn — ref the original"
               (get (graph-at "file=sub%2Fapi-next.edn&compare=next") "error")))
        (is (= "invalid compare suffix: \"a b\"" (get (graph-at "file=lone.edn&compare=a%20b") "error")))
        (is (= "invalid compare suffix: \"\"" (get (graph-at "file=lone.edn&compare=") "error")))
        ;; /api/errors reads the same comparison
        (is (= {"error" nil "warnings" []} (api-errors "file=sub%2Fapi.edn&compare=next")))
        (is (= "invalid compare suffix: \"-x\"" (get (api-errors "file=lone.edn&compare=-x") "error")))))))

(deftest a-request-compare-overrides-the-startup-suffix
  (with-temp-dir*
    (fn [dir]
      (suffix-tree! dir)
      (write! dir "sub/api-v2.edn" "{:nodes {:h nil :v2 nil}}")
      (let [v2 (graph-at "file=sub%2Fapi.edn&compare=v2")]
        (is (= {"old" "sub/api.edn" "new" "sub/api-v2.edn"} (get v2 "compare")))
        (is (= "added" (get-in v2 ["nodes" "v2" "diff"])))
        (is (nil? (get-in v2 ["nodes" "h2"]))))
      ;; without one, the startup suffix still applies — strictly at the root
      (.delete (java.io.File. dir "root-next.edn"))
      (is (= "no root-next.edn — create it with: simpleviz fork root.edn next" (get (graph-at nil) "error"))))))

(deftest version-and-source-follow-a-request-compare
  (with-temp-dir*
    (fn [dir]
      (compare-tree! dir)
      (let [old (java.io.File. dir "sub/api.edn")
            new (java.io.File. dir "sub/api-next.edn")]
        (is (= (str (.lastModified old) "-" (.lastModified new))
               (get (json/parse-string (:body (serve/handler {:uri "/api/version" :query-string "file=sub%2Fapi.edn&compare=next"}))) "mtime")))
        (is (= (.lastModified old)
               (get (json/parse-string (:body (serve/handler {:uri "/api/version" :query-string "file=sub%2Fapi.edn"}))) "mtime")))
        (is (= (slurp old) (:body (serve/handler {:uri "/api/source" :query-string "file=sub%2Fapi.edn&compare=next&which=old"}))))
        (is (= (slurp new) (:body (serve/handler {:uri "/api/source" :query-string "file=sub%2Fapi.edn&compare=next&which=new"}))))
        (is (= 404 (:status (serve/handler {:uri "/api/source" :query-string "file=sub%2Fapi.edn&which=old"}))))))))

(deftest edit-and-create-follow-a-request-compare
  (with-temp-dir*
    (fn [dir]
      (compare-tree! dir)
      (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "sub/api.edn" :compare "next" :ops [{:op "add-node" :id "n"}]})))) "ok")))
      (is (clojure.string/includes? (slurp (java.io.File. dir "sub/api-next.edn")) ":n nil"))
      (is (not (clojure.string/includes? (slurp (java.io.File. dir "sub/api.edn")) ":n nil")))
      (is (true? (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "sub/api.edn" :ops [{:op "add-node" :id "p"}]})))) "ok")))
      (is (clojure.string/includes? (slurp (java.io.File. dir "sub/api.edn")) ":p nil"))
      (is (= "invalid compare suffix: \"a b\""
             (get (json/parse-string (:body (serve/handler (edit-req {:file "new" :path "lone.edn" :compare "a b" :ops [{:op "add-node" :id "x"}]})))) "error")))
      (is (= {"ok" true "created" "a/n-next.edn"} (create! {:path "a/n.edn" :file "new" :compare "next"})))
      (is (not (.exists (java.io.File. dir "a/n.edn"))))
      (is (= {"ok" true "created" "a/m.edn"} (create! {:path "a/m.edn" :file "new"})))
      (is (= "invalid compare suffix: \"\"" (get (create! {:path "a/q.edn" :file "new" :compare ""}) "error"))))))

(deftest an-embedded-compare-refuses-a-request-compare
  (let [png (temp-png* [(itxt* "simpleviz-edn" "{:nodes {:a {}}}")
                        (itxt* "simpleviz-edn-old" "{:nodes {}}")])]
    (serve! png)
    (is (= "compare is not available in an embedded compare" (get (graph-at "compare=next") "error")))
    (is (nil? (get (graph-at nil) "error")))))

(deftest copy-follows-a-request-compare
  ;; y y on a graph compared under its own suffix copies from that fork
  (with-temp-dir*
    (fn [dir]
      (compare-tree! dir)
      (spit (java.io.File. dir "sub/api-next.edn") "{:nodes {:only-in-fork nil}}")
      (let [copy! (fn [body] (json/parse-string (:body (serve/handler (copy-req body))) true))]
        (is (= [{:section "nodes" :id "only-in-fork"}]
               (:ids (copy! {:file "new" :path "sub/api.edn" :compare "next" :ids [{:section "nodes" :id "only-in-fork"}]}))))
        (is (= "unknown node \"only-in-fork\""
               (:error (copy! {:file "new" :path "sub/api.edn" :ids [{:section "nodes" :id "only-in-fork"}]}))))))))

(defn- calc-req
  ([body] (calc-req body nil))
  ([body opts] (assoc (edit-req body opts) :uri "/api/calc")))

(deftest calc-runs-each-tables-formulas
  (let [resp (serve/handler (calc-req {:tables [{:cells [["1"] ["2"] ["=(sum :a)"]]}
                                                {:cells [["12"] ["=(sum :a)"]] :defs "[:a] #(str %1 \"%\")"}]}))
        out (json/parse-string (:body resp) true)]
    (is (= 200 (:status resp)))
    (is (= {:value "3"} (get-in out [:tables 0 :results 2 0])))
    (is (nil? (get-in out [:tables 0 :results 0 0])))
    (is (= {:value "12%"} (get-in out [:tables 1 :results 1 0])))))

(deftest calc-is-a-guarded-post
  (is (= 405 (:status (serve/handler {:uri "/api/calc" :request-method :get}))))
  (is (= 403 (:status (serve/handler (calc-req {:tables []} {:headers {"origin" "http://evil.example"}})))))
  (let [resp (serve/handler (assoc (calc-req {:tables []}) :body (java.io.ByteArrayInputStream. (.getBytes "{" "UTF-8"))))]
    (is (= 400 (:status resp)))
    (is (some? (:error (json/parse-string (:body resp) true)))))
  (let [resp (serve/handler (calc-req {:tables "x"}))]
    (is (= 400 (:status resp)))))

(deftest calc-reads-a-tables-data-beside-its-md-file
  (let [dir (babashka.fs/create-temp-dir)
        md (str (babashka.fs/path dir "notes" "doc.md"))]
    (babashka.fs/create-dirs (babashka.fs/path dir "notes" "data"))
    (spit md "x")
    (spit (str (babashka.fs/path dir "notes" "data" "s.csv")) "item,qty\ntea,2\nmilk,3\n")
    (spit (str (babashka.fs/path dir "secret.csv")) "a\n1\n")
    (serve! (str (babashka.fs/path dir "root.edn")))
    (let [ask (fn [defs] (-> (serve/handler (calc-req {:path "notes/doc.md"
                                                        :tables [{:cells [["=(sum :b)"]] :defs defs}]}))
                             :body (json/parse-string true) (get-in [:tables 0 :results 0 0])))]
      (is (= {:value "5"} (ask ">> [s](data/s.csv)")))
      (is (re-find #"leaves the served folder" (:error (ask ">> [s](../../secret.csv)"))))
      (is (re-find #"no such file" (:error (ask ">> [s](data/gone.csv)"))))
      (is (re-find #"is not" (:error (ask ">> [s](doc.md)")))))
    (is (re-find #"md file" (-> (serve/handler (calc-req {:tables [{:cells [["=(sum :b)"]] :defs ">> [s](data/s.csv)"}]}))
                                :body (json/parse-string true) (get-in [:tables 0 :results 0 0 :error]))))))

;; --- :steps: states of the graph, edited at a step ----------------------

(def ^:private steps-file
  (str "{:nodes {:a nil :b nil} :edges {[:a :b] nil}\n"
       " :steps [{:name \"add c\" :edits [[[:nodes :c] :+ {:type \"cache\"}]]}\n"
       "         {:name \"broken\" :edits [[[:nodes :zz :x] :r 1]]}]}"))

(deftest graph-json-carries-each-step-as-a-graph
  (let [out (json/parse-string (serve/graph-json steps-file) true)]
    (is (= #{:a :b} (set (keys (:nodes out)))) "the top level is the base")
    (is (= ["add c" "broken"] (mapv :name (:steps out))))
    (is (= #{:a :b :c} (set (keys (get-in out [:steps 0 :graph :nodes])))))
    (is (= "cache" (get-in out [:steps 0 :graph :nodes :c :type])))
    (is (= "[[[:nodes :c] :+ {:type \"cache\"}]]" (get-in out [:steps 0 :edits])))
    (is (= #{:a :b :c} (set (keys (get-in out [:steps 1 :graph :nodes])))) "a broken step repeats the state")
    (is (= 1 (count (:warnings out))))
    (is (str/includes? (first (:warnings out)) "step 2 \"broken\""))))

(deftest graph-json-without-steps-has-no-steps-key
  (is (not (contains? (json/parse-string (serve/graph-json "{:nodes {:a nil}}")) "steps"))))

(deftest a-steps-warning-is-in-api-errors
  (let [p (temp-edn steps-file)]
    (serve! p)
    (is (= 1 (count (get (json/parse-string (:body (serve/handler {:uri "/api/errors"}))) "warnings"))))))

(deftest api-edit-at-a-step-writes-that-steps-edits
  (let [p (temp-edn steps-file)]
    (serve! p)
    (let [resp (serve/handler (edit-req {:file "new" :step 1 :ops [{:op "add-node" :id "d"}]}))]
      (is (true? (get (json/parse-string (:body resp)) "ok")))
      (let [g (edn/read-string (slurp p))]
        (is (= #{:a :b} (set (keys (:nodes g)))))
        (is (= [[[:nodes :c] :+ {:type "cache"}] [[:nodes :d] :+ nil]] (:edits (first (:steps g))))))
      (serve/handler (edit-req {:file "new" :ops [{:op "undo"}]}))
      (is (= steps-file (slurp p)) "undo takes the step edit back"))))

(deftest api-copy-at-a-step-copies-from-that-state
  (let [p (temp-edn steps-file)]
    (serve! p)
    (let [out (json/parse-string (:body (serve/handler (copy-req {:file "new" :step 1 :ids [{:section "nodes" :id "c"}]})))
                                 true)]
      (is (nil? (:error out)))
      (is (= [{:section "nodes" :id "c"}] (:ids out))))))

(deftest compare-json-ignores-steps
  (let [out (json/parse-string (serve/compare-json steps-file steps-file "a.edn" "b.edn") true)]
    (is (nil? (:steps out)))))

(deftest api-graph-compares-two-steps
  (let [p (temp-edn (str "{:nodes {:a nil :b {:name \"B\"}} :edges {[:a :b] nil}\n"
                         " :steps [{:name \"add c\" :edits [[[:nodes :c] :+ nil]]}\n"
                         "         {:name \"rename b, drop a\" :edits [[[:nodes :b :name] :r \"Bee\"] [[:nodes :a] :-] [[:edges [:a :b]] :-]]}]}"))]
    (serve! p)
    (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "steps=0,2"})) true)]
      (is (nil? (:error out)))
      (is (= {:old "start" :new "2 rename b, drop a"} (:compare out)))
      (is (= "removed" (get-in out [:nodes :a :diff])))
      (is (= "added" (get-in out [:nodes :c :diff])))
      (is (= "modified" (get-in out [:nodes :b :diff])))
      (is (= {:old "B" :new "Bee"} (get-in out [:nodes :b :changed :name])))
      (is (false? (:editable out)) "a comparison of steps is read-only")
      (is (nil? (:steps out))))
    (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "steps=2,1"})) true)]
      (is (= "added" (get-in out [:nodes :a :diff])) "either way round"))
    (is (= "no step 7" (:error (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "steps=0,7"})) true))))
    (is (some? (:error (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "steps=x"})) true))))))

(deftest a-file-nested-too-deep-to-read-breaks-no-other-graph
  ;; every graph view reads every .edn of the folder for its pairs
  (let [dir (.getCanonicalFile (.toFile (babashka.fs/create-temp-dir {:prefix "deep"})))
        deep (str (apply str (repeat 200000 "[")) (apply str (repeat 200000 "]")))]
    (spit (java.io.File. dir "g.edn") "{:nodes {:a {}}}")
    (.mkdirs (java.io.File. dir "sub"))
    (spit (java.io.File. dir "sub/deep.edn") deep)
    (serve! (str (java.io.File. dir "g.edn")))
    (let [resp (serve/handler {:uri "/api/graph"})]
      (is (= 200 (:status resp)))
      (is (nil? (get (json/parse-string (:body resp)) "error"))))
    (let [out (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string "file=sub/deep.edn"})))]
      (is (re-find #"nests too deeply" (str (get out "error")))))))

(deftest a-malformed-query-is-no-crash
  ;; any web page can send one: <img src="http://127.0.0.1:P/api/graphs?path=%zz">
  (let [dir (babashka.fs/create-temp-dir {:prefix "serve-test-logs"})]
    (try
      (serve! "examples/demo.edn")
      (with-redefs [log/default-dir (constantly (str dir))]
        (doseq [q ["path=%zz" "file=%e"]]
          (is (not= 500 (:status ((serve/guard serve/handler) {:uri "/api/graphs" :query-string q}))) q)
          (is (not= 500 (:status ((serve/guard serve/handler) {:uri "/api/graph" :query-string q}))) q)))
      (is (empty? (babashka.fs/list-dir dir)) "no crash report")
      (finally (babashka.fs/delete-tree dir)))))

(deftest the-debug-log-keeps-no-doc-text
  ;; a 409 answers with the file's text as it is on disk
  (let [dir (babashka.fs/create-temp-dir {:prefix "serve-test-logs"})
        logged (atom [])]
    (try
      (with-redefs [log/event! (fn [kind data] (swap! logged conj [kind data]))]
        ((serve/guard (fn [_] (#'serve/json-status-response 409 {:text "secret doc" :error "changed on disk"})))
         {:uri "/api/text"}))
      (is (= 1 (count @logged)))
      (is (not (re-find #"secret doc" (pr-str @logged))))
      (is (re-find #"changed on disk" (pr-str @logged)))
      (finally (babashka.fs/delete-tree dir)))))

(deftest the-watch-socket-answers-only-a-local-page
  ;; a browser lets any page open a websocket to localhost: the Origin
  ;; on the upgrade is the only thing that tells a foreign page apart
  (serve! "examples/demo.edn")
  (let [up {:uri "/api/watch" :websocket? true :server-port 7373}]
    (is (= 403 (:status (serve/handler (assoc up :headers {"origin" "http://evil.example"})))))
    (is (= 400 (:status (serve/handler {:uri "/api/watch" :headers {}}))))))

(defn- free-port []
  (with-open [s (java.net.ServerSocket. 0 0 (java.net.InetAddress/getByName "127.0.0.1"))]
    (.getLocalPort s)))

(deftest the-watch-socket-pushes-what-changed-on-disk
  (let [dir (babashka.fs/create-temp-dir {:prefix "serve-watch"})
        g (babashka.fs/file dir "g.edn")
        d (babashka.fs/file dir "notes.md")
        port (free-port)
        stop (do (spit g "{:nodes {:a {}}}")
                 (spit d "# Notes\n")
                 (serve! (str g))
                 (org.httpkit.server/run-server serve/handler {:port port :ip "127.0.0.1"}))
        got (java.util.concurrent.LinkedBlockingQueue.)
        next! #(some-> (.poll got 3 java.util.concurrent.TimeUnit/SECONDS) json/parse-string)
        touch! (fn [f text] (spit f text) (.setLastModified f (+ (.lastModified f) 2000)))]
    (serve/start-watcher!)
    (try
      (let [ws (babashka.http-client.websocket/websocket
                 {:uri (str "ws://127.0.0.1:" port "/api/watch")
                  :headers {"Origin" (str "http://localhost:" port)}
                  :on-message (fn [_ data _] (.put got (str data)))})]
        (try
          (babashka.http-client.websocket/send! ws (json/generate-string {:graph "" :md "notes.md"}))
          ;; the current state first, so a page that just (re)connected catches up
          (is (= #{{"kind" "graph"} {"kind" "md"}} (set [(next!) (next!)])))
          (touch! g "{:nodes {:a {} :b {}}}")
          (is (= {"kind" "graph"} (next!)))
          (touch! d "# Notes\nmore\n")
          (is (= {"kind" "md"} (next!)))
          ;; a new watch set replaces the old one
          (babashka.http-client.websocket/send! ws (json/generate-string {:graph "" :md nil}))
          (is (= {"kind" "graph"} (next!)))
          (touch! d "# Notes\neven more\n")
          (is (nil? (.poll got 600 java.util.concurrent.TimeUnit/MILLISECONDS)))
          (finally (babashka.http-client.websocket/close! ws))))
      (finally
        (stop)
        (babashka.fs/delete-tree dir)))))

;; ---- videos (/api/file with Range) and pictures in nodes (:image) ----

(defn- file-get [q & [range]]
  (serve/handler {:uri "/api/file" :query-string q :headers (if range {"range" range} {})}))

(deftest api-file-serves-a-video-in-ranges
  ;; a browser seeks in a video only when its ranges are answered
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "deck.md" "# deck"))
      (write! dir "clip.webm" (byte-array (range 10)))
      (write! dir "clip.mp4" (byte-array [1]))
      (is (= "video/mp4" (get-in (file-get "path=clip.mp4") [:headers "Content-Type"])))
      (let [whole (file-get "path=clip.webm")]
        (is (= 200 (:status whole)))
        (is (= "video/webm" (get-in whole [:headers "Content-Type"])))
        (is (= "bytes" (get-in whole [:headers "Accept-Ranges"])))
        (is (= (range 10) (body-bytes whole))))
      (doseq [[r content-range bytes] [["bytes=0-" "bytes 0-9/10" (range 10)]
                                       ["bytes=2-4" "bytes 2-4/10" [2 3 4]]
                                       ["bytes=8-99" "bytes 8-9/10" [8 9]]
                                       ["bytes=-3" "bytes 7-9/10" [7 8 9]]
                                       ["bytes=-99" "bytes 0-9/10" (range 10)]]]
        (let [resp (file-get "path=clip.webm" r)]
          (is (= 206 (:status resp)) r)
          (is (= content-range (get-in resp [:headers "Content-Range"])) r)
          (is (= "video/webm" (get-in resp [:headers "Content-Type"])) r)
          (is (= bytes (body-bytes resp)) r)))
      (doseq [r ["bytes=10-" "bytes=-0"]]
        (let [resp (file-get "path=clip.webm" r)]
          (is (= 416 (:status resp)) r)
          (is (= "bytes */10" (get-in resp [:headers "Content-Range"])) r)))
      ;; no range we know: the whole file, as the standard has it
      (doseq [r ["bytes=4-2" "bytes=-" "bytes=0-1,4-5" "lines=1-2" "bytes=x-"]]
        (is (= 200 (:status (file-get "path=clip.webm" r))) r)))))

(deftest api-file-answers-a-long-range-a-part-at-a-time
  ;; a film is never read into memory whole: the browser asks for the rest
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "deck.md" "# deck"))
      (write! dir "film.webm" (byte-array (+ 5 (* 4 1024 1024))))
      (let [resp (file-get "path=film.webm" "bytes=1-")]
        (is (= 206 (:status resp)))
        (is (= "bytes 1-4194304/4194309" (get-in resp [:headers "Content-Range"])))
        (is (= 4194304 (count (body-bytes resp))))))))

(defn- graph-of [& [query]]
  (json/parse-string (:body (serve/handler {:uri "/api/graph" :query-string query})) true))

(deftest a-node-image-comes-with-its-path-and-version
  (with-temp-dir*
    (fn [dir]
      (write! dir "img/logo.png" (byte-array [1 2 3]))
      (write! dir "sub/g.edn" "{:nodes {:a {:image \"../img/logo.png\"} :b {}}}")
      (serve! (write! dir "root.edn" "{:nodes {:r {:image \"img/logo.png\"}}}"))
      (is (= "img/logo.png" (get-in (graph-of) [:nodes :r :picture :path])))
      (let [g (graph-of "file=sub%2Fg.edn")]
        (is (= "img/logo.png" (get-in g [:nodes :a :picture :path])) "relative to the graph's own file")
        (is (string? (get-in g [:nodes :a :picture :v])))
        (is (nil? (get-in g [:nodes :b :picture])))
        (is (= [] (:warnings g)))))))

(deftest a-node-image-that-cannot-show-warns
  (with-temp-dir*
    (fn [dir]
      (write! dir "secret.png" (byte-array [1]))
      (serve! (write! dir "s/g.edn" (str "{:nodes {:a {:image \"nope.png\"} :b {:image \"../secret.png\"}"
                                         " :c {:image \"https://example.com/x.png\"}}"
                                         " :boxes {:z {:image \"x.png\" :components [:a]}}}")))
      (let [g (graph-of)]
        (is (every? (fn [n] (nil? (:picture n))) (vals (:nodes g))))
        (is (= #{"node \"a\": :image \"nope.png\" not found"
                 "node \"b\": :image \"../secret.png\" leaves the served folder"
                 "node \"c\": :image \"https://example.com/x.png\" is a web address; save the picture beside the graph"
                 "box \"z\": :image shows in nodes only"}
               (set (:warnings g))))))))

(deftest an-image-a-step-adds-warns-with-the-step
  ;; once: the base's own warning isn't repeated for each step
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" (str "{:nodes {:a {:image \"nope.png\"}}"
                                       " :steps [{:name \"one\" :edits [[[:nodes :b] :+ {:image \"gone.png\"}]]}"
                                       " {:name \"two\" :edits []}]}")))
      (is (= ["node \"a\": :image \"nope.png\" not found"
              "step 1 \"one\": node \"b\": :image \"gone.png\" not found"
              "step 2 \"two\": node \"b\": :image \"gone.png\" not found"]
             (:warnings (graph-of)))))))

(deftest an-image-that-names-no-picture-file-stays-an-ordinary-attribute
  ;; a container image, a number, a map: graphs had :image before this
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" (str "{:nodes {:a {:image \"nginx:1.27\"} :b {:image 3} :c {:image \"registry.io/app/api\"}}"
                                       " :boxes {:z {:image \"debian:12\" :components [:a]}}}")))
      (let [g (graph-of)]
        (is (= [] (:warnings g)))
        (is (= "nginx:1.27" (get-in g [:nodes :a :attrs :image])))
        (is (every? (fn [n] (nil? (:picture n))) (vals (:nodes g))))))))

(deftest a-ref-to-a-missing-video-warns
  ;; an .edn that isn't there yet is created on following; a video can't be
  (with-temp-dir*
    (fn [dir]
      (write! dir "there.webm" (byte-array [1]))
      (serve! (write! dir "g.edn" (str "{:nodes {:a {:ref \"there.webm\"} :b {:ref \"gone.mp4\"} :c {:ref \"new.edn\"}}"
                                       " :edges {[:a :b] {:ref \"gone.webm\"}} :boxes {:z {:ref \"../up.mp4\" :components [:c]}}}")))
      (is (= #{"node \"b\": :ref \"gone.mp4\" not found"
               "edge [a b]: :ref \"gone.webm\" not found"
               "box \"z\": :ref \"../up.mp4\" leaves the served folder"}
             (set (:warnings (graph-of))))))))

(deftest a-changed-picture-changes-the-graphs-version
  ;; so the page shows a picture written again without the graph changing
  (with-temp-dir*
    (fn [dir]
      (let [version #(get (json/parse-string (:body (serve/handler {:uri "/api/version"}))) "mtime")]
        (write! dir "a.png" (byte-array [1]))
        (serve! (write! dir "g.edn" "{:nodes {:a {:image \"a.png\"}} :steps [{:name \"s\" :edits [[[:nodes :b] :+ {:image \"b.png\"}]]}]}"))
        (let [v0 (version)]
          (is (= v0 (version)))
          (write! dir "a.png" (byte-array [1 2]))
          (let [v1 (version)]
            (is (not= v0 v1))
            (write! dir "b.png" (byte-array [1]))
            (is (not= v1 (version)) "one only a step shows too")))))))

(deftest a-comparison-keeps-its-nodes-pictures
  (with-temp-dir*
    (fn [dir]
      (write! dir "a.png" (byte-array [1]))
      (write! dir "b.png" (byte-array [1]))
      (write! dir "g-next.edn" "{:nodes {:x {:image \"b.png\"}}}")
      (serve! (write! dir "g.edn" "{:nodes {:x {:image \"a.png\"} :y {:image \"a.png\"}}}"))
      (let [g (graph-of "compare=next")]
        (is (= "b.png" (get-in g [:nodes :x :picture :path])))
        (is (= "modified" (get-in g [:nodes :x :diff])))
        (is (= "a.png" (get-in g [:nodes :y :picture :path])) "a removed node's too")))))

;; --- sketches ------------------------------------------------------------

(deftest a-sketchs-pictures-come-with-their-paths-and-versions
  (with-temp-dir*
    (fn [dir]
      (write! dir "img/a.png" (byte-array [1 2 3]))
      (serve! (write! dir "g.edn" (str "{:nodes {:a {:sketch [{:shape :image :src \"img/a.png\" :at [0 0] :size [9 9]}"
                                       " {:shape :image :src \"img/gone.png\" :at [0 0] :size [9 9]}]}}}")))
      (let [g (graph-of)
            v0 (:body (serve/handler {:uri "/api/version"}))]
        (is (= "img/a.png" (get-in g [:nodes :a :pictures :img/a.png :path])))
        (is (= ["node \"a\": :sketch picture \"img/gone.png\" not found"] (:warnings g)))
        (write! dir "img/a.png" (byte-array [1 2 3 4]))
        (is (not= v0 (:body (serve/handler {:uri "/api/version"}))) "a changed picture is news")))))

(defn- svg-with [v] (str "<?xml version=\"1.0\"?>\n<svg xmlns=\"http://www.w3.org/2000/svg\">"
                         "<metadata xmlns:simpleviz=\"https://github.com/sstoehrm/simpleviz\">"
                         "<simpleviz:source key=\"simpleviz-sketch\">" v "</simpleviz:source></metadata></svg>"))

(defn- sync! [m]
  (let [resp (serve/handler {:uri "/api/sketch" :request-method :post
                             :headers {"content-type" "application/json"}
                             :body (java.io.ByteArrayInputStream.
                                    (.getBytes (json/generate-string
                                                (update m :data (fn [^String s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes s "UTF-8"))))) "UTF-8"))})]
    (json/parse-string (:body resp) true)))

(defn- due [g id] (get-in g [:nodes id :sync-due]))

(def ^:private synced "{:nodes {:a {:sketch [{:shape :rect :at [0 0] :size [9 9]}] :sketch-size [64 64] :sync \"img/a.svg\"}}}")

(deftest a-synced-sketch-is-due-until-its-file-holds-it
  (with-temp-dir*
    (fn [dir]
      (let [path (write! dir "g.edn" synced)
            _ (serve! path)
            {:keys [v] :as d} (due (graph-of) :a)]
        (is (= "svg" (:format d)))
        (is (= {:ok true} (sync! {:id "a" :v v :data (svg-with v)})))
        (is (= (svg-with v) (slurp (str dir "/img/a.svg"))))
        (is (nil? (due (graph-of) :a)) "up to date")
        ;; any change of what it shows makes it due again
        (spit path (clojure.string/replace synced "[9 9]" "[8 9]"))
        (let [v2 (:v (due (graph-of) :a))]
          (is (and (some? v2) (not= v v2)))
          (is (some? (:error (sync! {:id "a" :v v :data (svg-with v)}))) "drawn from the sketch as it was")
          (is (= {:ok true} (sync! {:id "a" :v v2 :data (svg-with v2)}))))))))

(deftest a-sync-goes-by-what-its-pictures-hold-not-by-their-age
  ;; a fresh clone gives every file a new mtime
  (with-temp-dir*
    (fn [dir]
      (let [pic (write! dir "p.png" (byte-array [1 2 3]))]
        (serve! (write! dir "g.edn" "{:nodes {:a {:sketch [{:shape :image :src \"p.png\" :at [0 0] :size [9 9]}] :sync \"a.svg\"}}}"))
        (let [v (:v (due (graph-of) :a))]
          (is (= {:ok true} (sync! {:id "a" :v v :data (svg-with v)}))))
        (.setLastModified (java.io.File. pic) 1000000000000)
        (is (nil? (due (graph-of) :a)))
        (write! dir "p.png" (byte-array [1 2 4]))
        (is (some? (due (graph-of) :a)))))))

(deftest a-fork-leaves-its-originals-synced-picture-alone
  (with-temp-dir*
    (fn [dir]
      (let [orig (write! dir "g.edn" synced)
            _ (serve! orig)
            v (:v (due (graph-of) :a))
            _ (sync! {:id "a" :v v :data (svg-with v)})
            fork (write! dir "g-next.edn" (clojure.string/replace synced "[9 9]" "[8 9]"))]
        (serve! fork)
        (let [g (graph-of)]
          (is (nil? (due g :a)))
          (is (= ["node \"a\": :sync \"img/a.svg\" is written from the sketch in g.edn: name another file"] (:warnings g))))
        ;; the graph renamed: its picture goes with it
        (.delete (java.io.File. orig))
        (is (some? (due (graph-of) :a)))))))

(deftest a-graph-in-a-picture-syncs-nothing
  (serve! "test/fixtures/embedded.png")
  (is (clojure.string/includes? (str (:error (sync! {:id "a" :v "x" :data "x"}))) "read-only")))

(deftest a-sync-never-overwrites-a-picture-it-did-not-write
  (with-temp-dir*
    (fn [dir]
      (write! dir "img/a.svg" "<svg xmlns=\"http://www.w3.org/2000/svg\"/>")
      (serve! (write! dir "g.edn" synced))
      (let [g (graph-of)]
        (is (nil? (due g :a)))
        (is (= ["node \"a\": :sync \"img/a.svg\" is there already and no sketch of simpleviz's: delete it, or name another file"]
               (:warnings g)))
        (is (some? (:error (sync! {:id "a" :v "x" :data (svg-with "x")}))))
        (is (= "<svg xmlns=\"http://www.w3.org/2000/svg\"/>" (slurp (str dir "/img/a.svg"))))))))

(deftest what-is-posted-must-be-the-picture-asked-for
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" synced))
      (let [v (:v (due (graph-of) :a))]
        (doseq [bad ["no picture" (svg-with "other")]]
          (is (some? (:error (sync! {:id "a" :v v :data bad})))))
        (is (not (.exists (java.io.File. dir "img/a.svg"))))))))

(deftest a-sync-that-cannot-be-warns
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "s/g.edn" (str "{:nodes {:a {:sketch [] :sync \"../x.png\"} :b {:sketch [] :sync \"y.png\"}"
                                         " :c {:sketch [] :sync \"y.png\"}}}")))
      (let [g (graph-of)]
        (is (= ["node \"a\": :sync \"../x.png\" leaves the served folder"
                "node \"c\": :sync \"y.png\" is written by node \"b\" already"]
               (:warnings g)))
        (is (some? (due g :b)))
        (is (nil? (due g :c)))))))

(deftest a-comparison-syncs-nothing
  (with-temp-dir*
    (fn [dir]
      (write! dir "g-next.edn" synced)
      (serve! (write! dir "g.edn" synced) "next")
      (is (nil? (due (graph-of) :a))))))

(deftest sketches-showing-each-others-files-settle
  ;; writing one must not make the other due, for ever
  (with-temp-dir*
    (fn [dir]
      (serve! (write! dir "g.edn" (str "{:nodes {:a {:sketch [{:shape :image :src \"b.svg\" :at [0 0] :size [9 9]}] :sync \"a.svg\"}"
                                       " :b {:sketch [{:shape :image :src \"a.svg\" :at [0 0] :size [9 9]}] :sync \"b.svg\"}}}")))
      (dotimes [_ 2]
        (doseq [id [:a :b]]
          (when-let [v (:v (due (graph-of) id))] (sync! {:id (name id) :v v :data (svg-with v)}))))
      (let [g (graph-of)]
        (is (nil? (due g :a)))
        (is (nil? (due g :b)))))))

(deftest the-pictures-of-the-folder-are-listed-from-the-graph
  (with-temp-dir*
    (fn [dir]
      (doseq [f ["a.png" "img/b.jpg" "sub/c.svg" ".hidden/x.png" "node_modules/y.png" "n.md"]] (write! dir f "x"))
      (write! dir "sub/g.edn" "{}")
      (serve! (write! dir "root.edn" "{}"))
      (is (= {:files [{:path "a.png" :src "../a.png"} {:path "img/b.jpg" :src "../img/b.jpg"} {:path "sub/c.svg" :src "c.svg"}]
              :truncated false}
             (json/parse-string (:body (serve/handler {:uri "/api/pictures" :query-string "file=sub%2Fg.edn"})) true))))))
