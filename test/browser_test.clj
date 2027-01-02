(ns browser-test
  (:require [babashka.fs :as fs]
            [browser]
            [clojure.string :as str]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [org.httpkit.server :as srv]
            [proc-util]
            [session]))

(defn- finder [{:keys [env on-path files]}]
  (browser/find-browser {:env #(get env %) :which #(get on-path %) :exists? #(contains? (set files) %)}))

(deftest the-override-wins
  (is (= {:path "/opt/c/chrome"}
         (finder {:env {"SIMPLEVIZ_BROWSER" "/opt/c/chrome"} :files ["/opt/c/chrome"]
                  :on-path {"chromium" "/usr/bin/chromium"}})))
  (is (= {:path "/usr/bin/brave"} (finder {:env {"SIMPLEVIZ_BROWSER" "brave"} :on-path {"brave" "/usr/bin/brave"}}))))

(deftest an-override-that-is-not-there-is-an-error
  (is (= {:error "SIMPLEVIZ_BROWSER=nope not found"}
         (finder {:env {"SIMPLEVIZ_BROWSER" "nope"} :on-path {"chromium" "/usr/bin/chromium"}}))))

(deftest path-order-then-mac-apps
  (is (= {:path "/usr/bin/google-chrome"}
         (finder {:on-path {"chromium" "/usr/bin/chromium" "google-chrome" "/usr/bin/google-chrome"}})))
  (is (= {:path "/Applications/Chromium.app/Contents/MacOS/Chromium"}
         (finder {:files ["/Applications/Chromium.app/Contents/MacOS/Chromium"]}))))

(deftest nothing-found
  (is (= {:error "export needs Chrome or Chromium — install one or set SIMPLEVIZ_BROWSER"} (finder {}))))

(deftest snaps-are-recognized
  (is (= "chromium" (browser/snap-name "/snap/bin/chromium" "/usr/bin/snap")))
  ;; newer snapd: /usr/bin/snap is itself a link, to /usr/lib/snapd/snapd
  (is (= "chromium" (browser/snap-name "/snap/bin/chromium" "/usr/lib/snapd/snapd")))
  (is (= "chromium" (browser/snap-name "/snap/chromium/3235/usr/lib/chromium-browser/chrome"
                                       "/snap/chromium/3235/usr/lib/chromium-browser/chrome")))
  (is (nil? (browser/snap-name "/usr/bin/google-chrome" "/opt/google/chrome/chrome"))))

(deftest profile-parent-follows-the-snap
  (is (= "/home/u/snap/chromium/common" (browser/profile-parent "chromium" "/home/u" "/tmp")))
  (is (= "/tmp" (browser/profile-parent nil "/home/u" "/tmp"))))

;; --- a real browser: skipped without one ------------------------------

(def ^:private found (browser/find-browser))

(defmacro ^:private with-real-browser [& body]
  `(if-let [~'path (:path found)]
     (do ~@body)
     (println "browser-test: no browser found, real-browser tests skipped")))

(deftest a-browser-starts-answers-and-is-cleaned-up
  (with-real-browser
    (let [seen (atom nil)]
      (browser/with-browser path
        (fn [conn profile]
          (reset! seen profile)
          (let [page (browser/open-page conn)]
            (try (is (= 2 (browser/evaluate page "Promise.resolve(1 + 1)" 5000)))
                 (finally (browser/close-page page))))
          (is (fs/directory? profile))))
      (is (not (fs/exists? @seen)) "profile folder deleted"))))

(deftest a-browser-is-asked-to-close-before-it-is-killed
  ;; Chrome 158 on GitHub's runners takes 5 s to exit on SIGTERM
  (with-real-browser
    (let [kill p/destroy-tree
          running (atom [])]
      (with-redefs [p/destroy-tree (fn [proc] (swap! running conj (p/alive? proc)) (kill proc))]
        (browser/with-browser path (fn [_ _] nil)))
      (is (= [false] @running) "it had exited by the time it would be killed"))))

(deftest a-browser-that-will-not-close-is-killed
  (let [profile (str (fs/create-temp-dir {:prefix "profile"}))
        proc (p/process ["sleep" "30"])
        sent (atom [])]
    (with-redefs [browser/close-timeout-ms 200]
      (#'browser/stop! proc {:send! #(swap! sent conj (:method %)) :ids (atom 0)} profile))
    (is (= ["Browser.close"] @sent))
    (is (not (p/alive? proc)))
    (is (not (fs/exists? profile)))))

(deftest the-browser-opens-no-debugging-port
  ;; another user of the machine could drive a browser through one
  (with-real-browser
    (browser/with-browser path
      (fn [_ profile]
        (is (not (fs/exists? (fs/path profile "DevToolsActivePort"))))
        (let [cmd (:out (p/shell {:out :string :err :string :continue true} "pgrep" "-af" profile))]
          (is (str/includes? cmd "--remote-debugging-pipe"))
          (is (not (str/includes? cmd "--remote-debugging-port"))))))))

(deftest a-failure-inside-still-cleans-up
  (with-real-browser
    (let [seen (atom nil)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                            (browser/with-browser path
                              (fn [_ profile] (reset! seen profile) (throw (ex-info "boom" {}))))))
      (is (not (fs/exists? @seen))))))

(deftest evaluate-returns-values-and-page-errors
  (with-real-browser
    (browser/with-browser path
      (fn [conn _]
        (let [page (browser/open-page conn)]
          (try
            (is (= {:data "ok"} (browser/evaluate page "Promise.resolve({data: 'ok'})" 5000)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Graph error: x$"
                                  (browser/evaluate page "Promise.reject(new Error('Graph error: x'))" 5000)))
            (finally (browser/close-page page))))))))

(deftest export-page-loads-the-page-and-awaits-its-hook
  ;; the hook is defined by a module script, as app.mjs defines it
  (with-real-browser
    (let [html (str "<!doctype html><script type=module>"
                    "window.simplevizExport = (o) => Promise.resolve({data: o.format + ':' + o.theme});"
                    "</script>")
          stop (srv/run-server (fn [_] {:status 200 :headers {"content-type" "text/html"} :body html})
                               {:port 0 :ip "127.0.0.1" :legacy-return-value? false})]
      (try
        (browser/with-browser path
          (fn [conn _]
            (is (= {:data "svg:nord"} (browser/export-page! conn (str "http://127.0.0.1:" (srv/server-port stop))
                                                              {:format "svg" :theme "nord" :timeout-ms 10000})))))
        (finally (srv/server-stop! stop))))))

(deftest a-browser-that-cannot-start-is-a-clear-error-and-leaves-nothing
  ;; executable, but no program: exec itself fails
  (let [fake (str (fs/create-temp-file {:prefix "not-a-browser"}))
        ;; its own: other tests' browsers keep their profiles in the shared one
        parent (str (fs/create-temp-dir {:prefix "profiles"}))]
    (spit fake "just text\n")
    (fs/set-posix-file-permissions fake "rwx------")
    (try
      (with-redefs [browser/profile-parent (constantly parent)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^could not start not-a-browser"
                              (browser/with-browser fake (fn [_ _] :unreachable)))))
      (is (empty? (fs/list-dir parent)) "no profile folder left")
      (finally (fs/delete fake) (fs/delete-tree parent)))))

(deftest a-browser-that-never-answers-times-out-with-its-last-stderr-lines
  ;; starts, says something, never answers on its debugging pipe
  (let [fake (str (fs/create-temp-file {:prefix "slow-browser"}))]
    (spit fake "#!/bin/sh\necho 'still warming up' >&2\nexec sleep 30\n")
    (fs/set-posix-file-permissions fake "rwx------")
    (try
      (with-redefs [browser/launch-timeout-ms 1000]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"^slow-browser\S* did not start within 1 s: still warming up$"
                              (browser/with-browser fake (fn [_ _] :unreachable)))))
      (finally (fs/delete fake)))))

(defn- browser-running? [profile]
  (zero? (:exit (p/shell {:out :string :err :string :continue true} "pgrep" "-f" profile))))

(deftest a-terminated-export-still-stops-the-browser-and-deletes-the-profile
  ;; a timeout kills bb with SIGTERM, not the whole process group
  (with-real-browser
    (let [proc (p/process ["bb" "--config" (str proc-util/repo-root "/bb.edn") "-e"
                           (str "(require 'browser) (browser/with-browser " (pr-str path)
                                " (fn [_ profile] (println profile) (flush) (Thread/sleep 60000)))")]
                          {:err :inherit})
          profile (.readLine (io/reader (:out proc)))]
      (is (fs/directory? profile))
      (p/destroy proc)
      (deref proc 20000 nil)
      (Thread/sleep 500)
      (is (not (browser-running? profile)) "browser stopped")
      (is (not (fs/exists? profile)) "profile deleted"))))

(defn- eval-on-served-page
  "Serve `file` (holding `text`) from a fresh folder, open it in the
  browser at `path` and evaluate `js` there; its value. The server keeps
  your choices in `home` (default: a fresh one), never in ~/.simpleviz.
  `extra` maps more file names in the folder to their text or bytes; `size`
  ({:width :height}) sets the window's, else the browser's default;
  `later`, when given, is called with the folder once the page is open,
  on another thread, so it can change files while `js` waits; `at`
  opens that path below the server's URL instead of the folder itself."
  [path file text js & {:keys [home extra size later at]}]
  (let [dir (fs/create-temp-dir {:prefix "served-page"})
        ;; beside the folder, not in it: its servers/ registry holds .edn files
        own-home (fs/create-temp-dir {:prefix "served-home"})
        port (proc-util/free-port)
        _ (spit (str (fs/path dir file)) text)
        _ (doseq [[f t] extra] (io/copy t (io/file (str (fs/path dir f)))))
        srv (proc-util/start ["bb" "--config" (str proc-util/repo-root "/bb.edn") "serve" file
                              "--port" (str port)]
                             :dir dir
                             :env {"SIMPLEVIZ_HOME" (str (or home own-home))})]
    (try
      (let [[_ url] (proc-util/await-line srv #"serving .* at (http://localhost:\d+/\S+)$" 20000)]
        (is (some? url))
        (browser/with-browser path
          (fn [conn _]
            (let [page (browser/open-page conn)]
              (try
                (when (some? size) (browser/set-viewport! page size))
                (browser/navigate! page (str url "/" at))
                (when later (future (later dir)))
                (browser/evaluate page js 10000)
                (finally (browser/close-page page)))))))
      (finally (proc-util/stop srv) (fs/delete-tree dir) (fs/delete-tree own-home)))))

(deftest the-launch-file-opens-the-page
  ;; what the desktop browser gets in place of the URL itself
  (with-real-browser
    (let [dir (fs/create-temp-dir {:prefix "served-page"})
          home (fs/create-temp-dir {:prefix "served-home"})
          _ (spit (str (fs/path dir "g.edn")) "{:nodes {:a {}}}")
          srv (proc-util/start ["bb" "--config" (str proc-util/repo-root "/bb.edn") "serve" "g.edn"
                                "--port" (str (proc-util/free-port))]
                               :dir dir :env {"SIMPLEVIZ_HOME" (str home)})]
      (try
        (let [[_ url] (proc-util/await-line srv #"serving .* at (http://localhost:\d+/\S+)$" 20000)
              ;; in your home, as for real: a snap browser cannot read /tmp
              {:keys [uri delete!]} (session/launch-file! url {})]
          (try
            (browser/with-browser path
              (fn [conn _]
                (let [page (browser/open-page conn)]
                  (try
                    (browser/navigate! page uri)
                    ;; the refresh to the server comes after the file's load
                    ;; event and ends a script still running in the file
                    (is (= {:href (str url "/") :root "g.edn"}
                           (loop [tries 50]
                             (let [r (try (browser/evaluate
                                           page (str "(async () => {"
                                                     " if (!location.href.startsWith('http')) return null;"
                                                     " const root = await (await fetch('api/root')).json();"
                                                     " return {href: location.href, root: root.path};"
                                                     "})()")
                                           15000)
                                          (catch clojure.lang.ExceptionInfo e
                                            (if (re-find #"navigated" (ex-message e)) nil (throw e))))]
                               (if (and (nil? r) (pos? tries))
                                 (do (Thread/sleep 200) (recur (dec tries)))
                                 r)))))
                    (finally (browser/close-page page))))))
            (finally (delete!))))
        (finally (proc-util/stop srv) (fs/delete-tree dir) (fs/delete-tree home))))))

(defn- rewrite-later!
  "A `later` for eval-on-served-page: after a second, `file` in the
  folder holds `text` — its mtime moved on, as a save in an editor does."
  [file text]
  (fn [dir]
    (Thread/sleep 1000)
    (let [f (fs/file dir file)]
      (spit f text)
      (.setLastModified f (+ (.lastModified f) 2000)))))

(deftest a-graph-changed-on-disk-shows-without-a-reload
  (with-real-browser
    ;; and, nothing changing, the page asks the server nothing
    (is (= {:nodes ["a" "b"] :idle-fetches 0}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {}}}"
            (str "(async () => {"
                 " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                 " const app = await import('./js/simpleviz/app.mjs');"
                 " const ids = () => Object.keys(app.state.val.graph?.nodes ?? {}).sort();"
                 " for (let i = 0; i < 60; i++) { if (ids().length > 1) break; await sleep(100); }"
                 " await sleep(300); let n = 0; const f = window.fetch;"
                 " window.fetch = (...a) => { n++; return f(...a); };"
                 " await sleep(2500);"
                 " return {nodes: ids(), 'idle-fetches': n}; })()")
            :later (rewrite-later! "g.edn" "{:nodes {:a {} :b {}}}"))))))

(deftest live-reload-works-on-the-page-opened-by-its-file-name
  (with-real-browser
    (is (= ["a" "b"]
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {}}}"
            (str "(async () => {"
                 " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                 " const app = await import('./js/simpleviz/app.mjs');"
                 " const ids = () => Object.keys(app.state.val.graph?.nodes ?? {}).sort();"
                 " for (let i = 0; i < 60; i++) { if (ids().length > 1) break; await sleep(100); }"
                 " return ids(); })()")
            :at "index.html"
            :later (rewrite-later! "g.edn" "{:nodes {:a {} :b {}}}"))))))

(deftest an-md-page-changed-on-disk-shows-without-a-reload
  (with-real-browser
    (is (= "after"
           (eval-on-served-page
            path "notes.md" "before\n"
            (str "(async () => {"
                 " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                 " const text = () => document.getElementById('md-view')?.textContent.trim();"
                 " for (let i = 0; i < 80; i++) { if (text() === 'after') break; await sleep(100); }"
                 " return text(); })()")
            :later (rewrite-later! "notes.md" "after\n"))))))

(deftest markdown-heartbeats-finish-their-responses
  ;; An unread no-store response stays an active Chromium resource even
  ;; after its JS Response is collected. Completed resource timings catch
  ;; this without waiting hours for the heartbeat to exhaust loaders.
  (with-real-browser
    (is (= {:completed true :connected true}
           (eval-on-served-page
            path "notes.md" "# Notes\n"
            (str "(async () => {"
                 " const wait = ms => new Promise(ok => setTimeout(ok, ms));"
                 " while (!document.getElementById('md-view')) await wait(10);"
                 " const {tick} = await import('./js/simpleviz/app.mjs');"
                 " performance.clearResourceTimings();"
                 " for (let i = 0; i < 3; i++) await tick();"
                 " await wait(50);"
                 " return {completed: performance.getEntriesByType('resource')"
                 "   .filter(e => new URL(e.name).pathname.endsWith('/api/root')).length >= 3,"
                 "  connected: !document.querySelector('#banner')?.textContent.includes('Not connected')};"
                 "})()"))))))

(deftest the-doc-panel-scrolls-and-the-canvas-does-not-zoom
  ;; the panel sits inside #canvas-wrap; its wheel must stay the doc's,
  ;; rendered and, after Edit, the textarea's
  (with-real-browser
    (is (= {:view {:prevented false :overflows true} :text {:prevented false :overflows true}}
           (eval-on-served-page
            path "notes.md" (str/join "\n\n" (map #(str "line " %) (range 300)))
            (str "new Promise(ok => { let r = {}; const t = setInterval(() => {"
                 " const wheel = el => { const w = new WheelEvent('wheel', {deltaY: 100, bubbles: true, cancelable: true});"
                 "  el.dispatchEvent(w); return {prevented: w.defaultPrevented, overflows: el.scrollHeight > el.clientHeight}; };"
                 " const view = document.getElementById('md-view');"
                 " if (!r.view) { if (!view || !view.textContent) return;"
                 "  r.view = wheel(view); document.querySelector('.md-mode').click(); return; }"
                 " const ta = document.getElementById('md-text');"
                 " if (!ta || !ta.value) return; clearInterval(t);"
                 " r.text = wheel(ta); ok(r); }, 50); })"))))))

(deftest a-graph-link-opens-beside-the-md-page
  ;; a link of the rendered md page shows the graph to the right of the
  ;; text, the link highlighted — and, after Edit, its line's » — and the
  ;; canvas shifted past the column; × closes it
  (with-real-browser
    (is (= {:side "g.edn" :open true :mark-open true :shifted true :closed true}
           (eval-on-served-page
            path "notes.md" "See [the graph](g.edn).\n"
            (str "new Promise(ok => { let step = 0, r = null; const t = setInterval(() => {"
                 " const link = document.querySelector('#md-view a.md-link');"
                 " if (step === 0) { if (!link) return; link.click(); step = 1; return; }"
                 " const bar = document.getElementById('side-bar');"
                 " const wrap = document.getElementById('canvas-wrap');"
                 " if (step === 1) { if (!bar || bar.querySelector('.side-loading')) return;"
                 "  const panel = document.getElementById('md-panel');"
                 "  r = {side: new URLSearchParams(location.search).get('side'),"
                 "       open: !!document.querySelector('#md-view a.md-link.open'),"
                 "       shifted: panel.offsetWidth > 0 && wrap.style.left === panel.offsetWidth + 'px'};"
                 "  document.querySelector('.md-mode').click(); step = 2; return; }"
                 " if (step === 2) { const mark = document.querySelector('.md-mark'); if (!mark) return;"
                 "  r['mark-open'] = mark.classList.contains('open');"
                 "  bar.querySelector('[aria-label=Close]').click(); step = 3; return; }"
                 " clearInterval(t);"
                 " r.closed = !document.getElementById('side-bar') && wrap.style.left === '0px'"
                 "   && !document.querySelector('.md-mark.open') && !location.search.includes('side');"
                 " ok(r); }, 50); })")
            :extra {"g.edn" "{:nodes {:a {}}}"})))))

(deftest a-compare-link-opens-the-comparison-beside-the-md-page
  ;; [x](g.edn?compare=next): the graph beside the text is compared with
  ;; g-next.edn, an edit there goes to the fork, × drops the comparison
  (with-real-browser
    (is (= {:compare "next" :legend true :open true :fork true :original false :closed true}
           (eval-on-served-page
            path "notes.md" "See [the change](g.edn?compare=next) and [the graph](g.edn).\n"
            (str "new Promise(ok => { let step = 0, r = {}; const t = setInterval(async () => {"
                 " if (step === 0) { const link = document.querySelector('#md-view a.md-link'); if (!link) return;"
                 "  link.click(); step = 1; return; }"
                 " const bar = document.getElementById('side-bar');"
                 " if (step === 1) { const legend = document.getElementById('diff-legend');"
                 "  if (!bar || bar.querySelector('.side-loading') || !legend) return;"
                 "  r.compare = new URLSearchParams(location.search).get('compare');"
                 "  r.legend = legend.innerText.includes('g-next.edn');"
                 "  r.open = [...document.querySelectorAll('#md-view a.md-link.open')].map(a => a.innerText).join() === 'the change';"
                 "  [...document.querySelectorAll('#selection-toolbar button')].find(b => b.innerText.startsWith('new')).click();"
                 "  step = 6; return; }"
                 " if (step === 6) { const b = [...document.querySelectorAll('#chord-popout button')].find(b => b.innerText.startsWith('new node'));"
                 "  if (!b) return; b.click(); step = 2; return; }"
                 " if (step === 2) { const input = document.querySelector('.id-entry-input'); if (!input) return;"
                 "  input.value = 'queue'; input.dispatchEvent(new Event('input', {bubbles: true}));"
                 "  input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true})); step = 3; return; }"
                 " if (step === 3) { step = 4;"
                 "  const src = async w => (await fetch('api/source?file=g.edn&compare=next&which=' + w)).text();"
                 "  const fork = await src('new'); if (!fork.includes(':queue')) { step = 3; return; }"
                 "  r.fork = true; r.original = (await src('old')).includes(':queue');"
                 "  bar.querySelector('[aria-label=Close]').click(); step = 5; return; }"
                 " if (step === 4) return;"
                 " clearInterval(t);"
                 " r.closed = !document.getElementById('side-bar') && !location.search.includes('compare');"
                 " ok(r); }, 50); })")
            :extra {"g.edn" "{:nodes {:a {}}}" "g-next.edn" "{:nodes {:a {} :b {}}}"})))))

(deftest a-compared-node-shows-its-changed-non-string-values
  ;; selected in a comparison, :a lists its changed :n, a number, and
  ;; :tags, a vector, as old → new
  (with-real-browser
    (is (= {:changes ["n" "1 → 2" "tags" "[\"x\"] → —"] :errors []}
           (eval-on-served-page
            path "notes.md" "[the change](g.edn?compare=next)\n"
            (str "new Promise(ok => { const errors = [];"
                 " window.addEventListener('error', e => errors.push(String(e.message)));"
                 " let step = 0, tries = 0; const t = setInterval(() => {"
                 " const done = changes => { clearInterval(t); ok({changes, errors}); };"
                 " if (++tries > 150) return done(null);"
                 " if (step === 0) { const link = document.querySelector('#md-view a.md-link'); if (!link) return;"
                 "  link.click(); step = 1; return; }"
                 " if (step === 1) { const c = document.getElementById('canvas');"
                 "  if (!c || !document.getElementById('diff-legend')) return;"
                 "  const r = c.getBoundingClientRect();"
                 "  for (let x = r.left; x < r.right; x += 8) for (let y = r.top; y < r.bottom; y += 8) {"
                 "   const at = {clientX: x, clientY: y, bubbles: true};"
                 "   c.dispatchEvent(new PointerEvent('pointermove', at));"
                 "   if (getComputedStyle(c).cursor === 'pointer') { c.dispatchEvent(new MouseEvent('click', at)); step = 2; return; } }"
                 "  return; }"
                 " if (errors.length) return done(null);"
                 " const box = document.querySelector('#details .details-changes dl'); if (!box) return;"
                 " done([...box.children].map(e => e.textContent)); }, 50); })")
            :extra {"g.edn" "{:nodes {:a {:n 1 :tags [\"x\"]}}}"
                    "g-next.edn" "{:nodes {:a {:n 2}}}"})))))

(deftest the-name-prompt-beside-the-md-page-clears-the-steps-bar
  ;; the graph beside the md page has little room: the toolbar, its name
  ;; prompt open, keeps clear of the steps bar and inside the window
  (with-real-browser
    (doseq [size [nil {:width 1280 :height 720} {:width 1920 :height 1080}]]
      (is (= {:steps true :prompt true :overlap false :inside true}
             (eval-on-served-page
              path "notes.md" "See [the graph](g.edn).\n"
              (str "new Promise(ok => { let step = 0; const t = setInterval(() => {"
                   " if (step === 0) { const link = document.querySelector('#md-view a.md-link'); if (!link) return;"
                   "  link.click(); step = 1; return; }"
                   " if (step === 1) { const b = [...document.querySelectorAll('#selection-toolbar button')].find(b => b.innerText.startsWith('new'));"
                   "  if (!b) return; b.click(); step = 2; return; }"
                   " if (step === 2) { const b = [...document.querySelectorAll('#chord-popout button')].find(b => b.innerText.startsWith('new node'));"
                   "  if (!b) return; b.click(); step = 3; return; }"
                   " const input = document.querySelector('.id-entry-input'), steps = document.getElementById('steps-bar');"
                   " if (!input || !steps) return; clearInterval(t);"
                   " const a = document.getElementById('selection-toolbar').getBoundingClientRect(), b = steps.getBoundingClientRect();"
                   " ok({steps: true, prompt: document.activeElement === input,"
                   "     overlap: a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom,"
                   "     inside: a.right <= innerWidth}); }, 50); })")
              :extra {"g.edn" "{:nodes {:a {}}}"} :size size))
        (str "at " (or size "the default size"))))))

(deftest the-toolbar-beside-the-md-page-sits-between-the-steps-bar-and-the-inspector
  ;; the new node is selected: the inspector opens on the right and the
  ;; toolbar keeps to the room between it and the steps bar
  (with-real-browser
    (is (= {:inspecting true :clear-of-steps true :clear-of-inspector true}
           (eval-on-served-page
            path "notes.md" "See [the graph](g.edn).\n"
            (str "new Promise(ok => { let step = 0; const t = setInterval(() => {"
                 " const tb = () => [...document.querySelectorAll('#selection-toolbar button')];"
                 " if (step === 0) { const link = document.querySelector('#md-view a.md-link'); if (!link) return;"
                 "  link.click(); step = 1; return; }"
                 " if (step === 1) { const b = tb().find(b => b.innerText.startsWith('new')); if (!b) return; b.click(); step = 2; return; }"
                 " if (step === 2) { const b = [...document.querySelectorAll('#chord-popout button')].find(b => b.innerText.startsWith('new node'));"
                 "  if (!b) return; b.click(); step = 3; return; }"
                 " if (step === 3) { const input = document.querySelector('.id-entry-input'); if (!input) return;"
                 "  input.value = 'queue'; input.dispatchEvent(new Event('input', {bubbles: true}));"
                 "  input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true})); step = 4; return; }"
                 " const details = document.getElementById('details'), steps = document.getElementById('steps-bar');"
                 " if (!document.getElementById('root').classList.contains('inspecting') || !details || !steps) return;"
                 " clearInterval(t);"
                 " const a = document.getElementById('selection-toolbar').getBoundingClientRect();"
                 " ok({inspecting: true, 'clear-of-steps': steps.getBoundingClientRect().right <= a.left,"
                 "     'clear-of-inspector': a.right <= details.getBoundingClientRect().left}); }, 50); })")
            :extra {"g.edn" "{:nodes {:a {}}}"} :size {:width 1920 :height 1080})))))

(deftest a-presentation-steps-through-its-slides
  ;; Present: the title slide alone and centered, every tool hidden but
  ;; Leave; → shows the next slide and what its >> names beside it — a
  ;; graph (read-only), an md file, a plain image; Esc leaves
  (with-real-browser
    (is (= {:title {:title true :h1 "The Deck" :slide "1" :tools false :leave true}
            :graph {:h1 "Graph slide" :side "g.edn" :slide "2" :shifted true :editing false}
            :md {:side-md "hello" :side nil}
            :image {:loaded true :counter "4 / 4"}
            :left {:slide nil :view true}}
           (eval-on-served-page
            path "deck.md"
            "---\n# The Deck\n## the sub\nme\n\n---\n>> [the graph](g.edn)\n# Graph slide\n\ntext\n---\n>> [notes](./notes.md)\n# Md slide\n---\n>> ![a picture](pic.svg)\n# Image slide\n"
            (str "new Promise(ok => { let step = 0; const r = {};"
                 " const q = k => new URLSearchParams(location.search).get(k);"
                 " const key = k => document.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"
                 " const t = setInterval(() => {"
                 " const slide = document.getElementById('present-slide');"
                 " if (step === 0) { const b = document.querySelector('.md-present'); if (!b) return; b.click(); step = 1; return; }"
                 " if (step === 1) { if (!slide) return;"
                 "  r.title = {title: slide.classList.contains('title'), h1: slide.querySelector('h1').textContent, slide: q('slide'),"
                 "   tools: !!document.querySelector('#theme-select, #help-btn, #trail, #side-bar, .md-head'),"
                 "   leave: !!document.getElementById('present-leave')};"
                 "  key('ArrowRight'); step = 2; return; }"
                 " if (step === 2) { if (q('side') !== 'g.edn' || slide.querySelector('h1').textContent !== 'Graph slide') return;"
                 "  const panel = document.getElementById('md-panel'), wrap = document.getElementById('canvas-wrap');"
                 "  r.graph = {h1: slide.querySelector('h1').textContent, side: q('side'), slide: q('slide'),"
                 "   shifted: panel.offsetWidth > 0 && wrap.style.left === panel.offsetWidth + 'px',"
                 "   editing: !!document.querySelector('#selection-toolbar, #undo-btn')};"
                 "  key(' '); step = 3; return; }"
                 " if (step === 3) { const md = document.querySelector('#present-side .md-doc');"
                 "  if (!md || !md.textContent.includes('hello')) return;"
                 "  r.md = {'side-md': md.querySelector('p').textContent, side: q('side')};"
                 "  key('End'); step = 4; return; }"
                 " if (step === 4) { const img = document.querySelector('#present-side img');"
                 "  if (!img || !img.complete) return;"
                 "  r.image = {loaded: img.naturalWidth > 0, counter: document.getElementById('present-counter').textContent};"
                 "  key('Escape'); step = 5; return; }"
                 " if (slide) return; clearInterval(t);"
                 " r.left = {slide: q('slide'), view: !!document.getElementById('md-view')}; ok(r); }, 50); })")
            :extra {"g.edn" "{:nodes {:a {}}}"
                    "notes.md" "# Notes\n\nhello\n"
                    "pic.svg" "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"><rect width=\"10\" height=\"10\"/></svg>"})))))

(deftest a-slide-link-names-the-step-to-show-or-compare
  ;; >> [x](g.edn?step=1..2) opens the graph comparing step 1 with step 2;
  ;; the next slide's ?step=cache on the same graph moves it to that step;
  ;; a step the graph doesn't have shows the start and says why, until
  ;; a slide shows one it has; a slide on it without ?step= shows the start
  (with-real-browser
    (is (= {:compared {:count "3 / 3" :label "shard" :from "cache →" :slide "2"}
            :step {:count "2 / 3" :label "cache" :from nil}
            :bad {:count "1 / 3" :banner "g.edn?step=nope — no step named \"nope\""}
            :back {:count "2 / 3" :banner nil}
            :plain {:count "1 / 3" :from nil}}
           (eval-on-served-page
            path "deck.md"
            "# Title\n---\n>> [c](g.edn?step=1..2)\n# Compared\n---\n>> [s](g.edn?step=cache)\n# Step\n---\n>> [b](g.edn?step=nope)\n# Bad\n---\n>> [p](g.edn)\n# Plain\n"
            (str "new Promise(ok => { let step = 0; const r = {};"
                 " const $ = s => document.querySelector(s);"
                 " const txt = s => $(s) ? $(s).textContent : null;"
                 " const key = k => document.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"
                 " const view = () => ({count: txt('#present-steps .ps-count'), label: txt('#present-steps .ps-name'),"
                 "  from: txt('#present-steps .ps-from')});"
                 " const t = setInterval(() => {"
                 " if (step === 0) { const b = $('.md-present'); if (!b) return; b.click(); step = 1; return; }"
                 " if (step === 1) { if (!$('#present-slide')) return; key('ArrowRight'); step = 2; return; }"
                 " if (step === 2) { if (txt('#present-steps .ps-from') !== 'cache →') return;"
                 "  r.compared = Object.assign(view(), {slide: new URLSearchParams(location.search).get('slide')});"
                 "  key('ArrowRight'); step = 3; return; }"
                 " if (step === 3) { if (txt('#present-steps .ps-count') !== '2 / 3') return;"
                 "  r.step = view(); key('ArrowRight'); step = 4; return; }"
                 " if (step === 4) { if (!$('#banner') || txt('#present-steps .ps-count') !== '1 / 3') return;"
                 "  r.bad = {count: txt('#present-steps .ps-count'), banner: txt('#banner .banner-text')};"
                 "  key('ArrowLeft'); step = 5; return; }"
                 " if (step === 5) { if (txt('#present-steps .ps-count') !== '2 / 3') return;"
                 "  r.back = {count: txt('#present-steps .ps-count'), banner: txt('#banner .banner-text')};"
                 "  key('End'); step = 6; return; }"
                 " if (txt('#present-steps .ps-count') !== '1 / 3') return; clearInterval(t);"
                 " r.plain = {count: txt('#present-steps .ps-count'), from: txt('#present-steps .ps-from')}; ok(r); }, 50); })")
            :extra {"g.edn" (str "{:nodes {:a {}} :steps [{:name \"cache\" :edits [[[:nodes :b] :+ {}]]}"
                                 " {:name \"shard\" :edits [[[:nodes :c] :+ {}]]}]}")})))))

(defn- present-then
  "JS for a served deck: press Present, wait 300 ms, press each key of
  `keys` with no pause between them, run `between` (JS statements) right
  after, and 1.5 s later resolve what the page shows."
  [keys between]
  (str "new Promise(ok => { const errs = [];"
       " window.addEventListener('error', e => errs.push(String(e.message)));"
       " const go = () => { const b = document.querySelector('.md-present'); if (!b) return setTimeout(go, 50);"
       " b.click();"
       " const key = k => document.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"
       " setTimeout(() => { " (apply str (map #(str "key('" % "'); ") keys)) between
       "  setTimeout(() => { const el = id => document.getElementById(id);"
       "   ok({errs, view: !!el('md-view'), banner: el('banner') && el('banner').textContent,"
       "       h1: el('present-slide') && el('present-slide').querySelector('h1').textContent,"
       "       side: el('present-side') && el('present-side').textContent,"
       "       query: location.search}); }, 1500); }, 300); };"
       " go(); })"))

(deftest a-slide-change-overtaken-by-another-still-lands
  ;; the same >> on two slides stepped through at once; a graph slide
  ;; left before its graph came; back while a slide's md file loads
  (with-real-browser
    (is (= {:h1 "B" :side "Noteshello"}
           (select-keys (eval-on-served-page
                         path "deck.md" "# Title\n---\n>> notes.md\n# A\n---\n>> notes.md\n# B\n"
                         (present-then ["ArrowRight" "ArrowRight"] "")
                         :extra {"notes.md" "# Notes\n\nhello\n"})
                        [:h1 :side])))
    (is (= {:h1 "B" :banner nil :query "?slide=3"}
           (select-keys (eval-on-served-page
                         path "deck.md" "# Title\n---\n>> g.edn\n# A\n---\n# B\n"
                         (present-then ["ArrowRight" "ArrowRight"] "")
                         :extra {"g.edn" "{:nodes {:a {}}}"})
                        [:h1 :banner :query])))
    (is (= {:errs [] :view true :h1 nil :side nil}
           (select-keys (eval-on-served-page
                         path "deck.md" "# Title\n---\n>> notes.md\n# A\n"
                         (present-then ["ArrowRight"]
                                       (str "history.pushState(null, '', location.pathname + '?file=other.md');"
                                            " window.dispatchEvent(new PopStateEvent('popstate'));"))
                         :extra {"notes.md" "# Notes\n\nhello\n" "other.md" "# Other\n"})
                        [:errs :view :h1 :side])))))

(deftest a-missing-graph-link-offers-the-graphs-to-copy-a-page-at-a-time
  ;; a link to a graph not there yet lists the served folder's graphs to
  ;; start it as a copy of: the first 200, the filter narrows them
  (with-real-browser
    (is (= {:shown 200 :note "The first 200 of 205 — type to narrow." :narrowed ["g-150.edn"] :none "No graph matches."}
           (eval-on-served-page
            path "notes.md" "See [the new one](new.edn).\n"
            (str "new Promise(ok => { let step = 0; const r = {};"
                 " const $ = s => document.querySelector(s), $$ = s => [...document.querySelectorAll(s)];"
                 " const type = v => { const f = $('.choose-filter'); f.value = v; f.dispatchEvent(new Event('input', {bubbles: true})); };"
                 " const t = setInterval(() => {"
                 " if (step === 0) { const a = $('#md-view a.md-link'); if (!a) return; a.click(); step = 1; return; }"
                 " if (step === 1) { if (!$('.choose-file')) return;"
                 "  r.shown = $$('.choose-file').length;"
                 "  r.note = $$('.choose-note').map(p => p.textContent).find(t => t.includes('narrow'));"
                 "  type('g-150'); step = 2; return; }"
                 " if (step === 2) { if ($$('.choose-file').length !== 1) return;"
                 "  r.narrowed = $$('.choose-file').map(b => b.textContent); type('zzz'); step = 3; return; }"
                 " if ($$('.choose-file').length) return; clearInterval(t);"
                 " r.none = $$('.choose-note').map(p => p.textContent).find(t => t.includes('matches')); ok(r); }, 50); })")
            :extra (into {} (map (fn [i] [(str "g-" i ".edn") "{:nodes {:a {}}}"]) (range 205))))))))

(deftest a-quiz-asks-and-locks
  ;; ??? holds → until Submit, then shows the answer locked, the right
  ;; choice and the explanation of the one picked; ?? takes a click, the
  ;; last of two quick ones wins; the answers are in deck.answers.edn and
  ;; come back locked when the deck is presented again
  (with-real-browser
    (is (= {:asked {:choices 2 :submit-disabled true :slide "2"}
            :blocked {:slide "2" :hint "Submit an answer to go on"}
            :locked {:wrong "Browser" :correct "Redis" :note "Per tab." :disabled true :slide "2"}
            :stored {:storage {:answer "Browser" :num 0} :poll {:answer "No" :num 1}}
            :again {:locked true :next "3"}}
           (eval-on-served-page
                path "deck.md"
                "# Quiz\n---\n??? storage\n# Where?\n- [ ] Browser\n  > Per tab.\n- [x] Redis\n  > Right: shared.\n---\n?? poll\n# Sure?\n- [ ] Yes\n- [ ] No\n"
                (str "new Promise(ok => { let step = 0; const r = {};"
                     " const q = k => new URLSearchParams(location.search).get(k);"
                     " const key = k => document.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"
                     " const $ = s => document.querySelector(s), $$ = s => [...document.querySelectorAll(s)];"
                     " const t = setInterval(async () => {"
                     " if (step === 0) { const b = $('.md-present'); if (!b) return; b.click(); step = 1; return; }"
                     " if (step === 1) { if (!$('#present-slide')) return; key('ArrowRight'); step = 2; return; }"
                     " if (step === 2) { if (!$('.ask-choice')) return;"
                     "  r.asked = {choices: $$('.ask-choice').length, 'submit-disabled': $('.ask-submit').disabled, slide: q('slide')};"
                     "  key('ArrowRight'); step = 3; return; }"
                     " if (step === 3) { if (!$('.ask-hint')) return;"
                     "  r.blocked = {slide: q('slide'), hint: $('.ask-hint').textContent};"
                     "  $$('.ask-choice')[0].click(); step = 4; return; }"
                     " if (step === 4) { if ($('.ask-submit').disabled) return; $('.ask-submit').click(); step = 5; return; }"
                     " if (step === 5) { if (!$('.ask.locked')) return;"
                     "  r.locked = {wrong: $('.ask-choice.wrong').textContent, correct: $('.ask-choice.correct').textContent,"
                     "   note: $('.ask-note').textContent, disabled: $$('.ask-choice').every(b => b.disabled), slide: q('slide')};"
                     "  key('ArrowRight'); step = 6; return; }"
                     " if (step === 6) { if (q('slide') !== '3') return; $$('.ask-choice')[0].click(); $$('.ask-choice')[1].click(); step = 7; return; }"
                     " if (step === 7) { if (!$('.ask-choice.chosen')) return;"
                     "  step = 9; clearInterval(t); await new Promise(go => setTimeout(go, 500));"
                     "  r.stored = (await (await fetch('api/answers?path=deck.md')).json()).answers;"
                     "  key('Escape');"
                     "  const t2 = setInterval(() => {"
                     "   if (step === 9) { const b = $('.md-present'); if (!b) return; b.click(); step = 10; return; }"
                     "   if (step === 10) { if (!$('#present-slide')) return; key('ArrowRight'); step = 11; return; }"
                     "   if (step === 11) { if (!$('.ask.locked')) return; r.again = {locked: true}; key('ArrowRight'); step = 12; return; }"
                     "   if (q('slide') !== '3') return; r.again.next = q('slide'); clearInterval(t2); ok(r); }, 50);"
                     "  return; }"
                     " }, 50); })"))))))

(deftest a-quiz-goes-on-when-an-answer-is-not-saved
  ;; the answers file can't be read, so no answer is written: the ???
  ;; still locks and the deck goes on, saying so on every slide after
  (with-real-browser
    (let [r (eval-on-served-page
             path "deck.md"
             "# T\n---\n??? q\n# Q\n- [ ] a\n- [x] b\n---\n# After\n"
             (str "new Promise(ok => { let step = 0; const r = {};"
                  " const q = k => new URLSearchParams(location.search).get(k);"
                  " const key = k => document.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"
                  " const $ = s => document.querySelector(s), $$ = s => [...document.querySelectorAll(s)];"
                  " const t = setInterval(() => {"
                  " if (step === 0) { const b = $('.md-present'); if (!b) return; b.click(); step = 1; return; }"
                  " if (step === 1) { if (!$('#present-slide')) return; key('ArrowRight'); step = 2; return; }"
                  " if (step === 2) { if (!$('.ask-choice')) return; $$('.ask-choice')[0].click(); step = 3; return; }"
                  " if (step === 3) { if ($('.ask-submit').disabled) return; $('.ask-submit').click(); step = 4; return; }"
                  " if (step === 4) { if (!$('.ask.locked') || !$$('.ask-error').some(e => e.textContent.includes('not saved'))) return;"
                  "  key('ArrowRight'); step = 5; return; }"
                  " if (q('slide') !== '3') return; clearInterval(t);"
                  " r.slide = q('slide'); r.h1 = $('#present-slide h1').textContent;"
                  " r.error = $$('.ask-error').map(e => e.textContent); ok(r); }, 50); })")
             :extra {"deck.answers.edn" "{:oops"})]
      (is (= {:slide "3" :h1 "After"} (select-keys r [:slide :h1])))
      (is (some #(re-find #"not saved \(q\): deck.answers.edn does not parse" %) (:error r)) (pr-str r)))))

(deftest a-slide-says-why-its-picture-does-not-show
  (with-real-browser
    (is (= {:h1 "A" :side "missing.jpg — no such picture, or not one the browser shows"}
           (select-keys (eval-on-served-page
                         path "deck.md" "# Title\n---\n>> missing.jpg\n# A\n"
                         (present-then ["ArrowRight"] ""))
                        [:h1 :side])))))

(deftest an-md-page-shows-its-pictures-and-footnotes
  ;; an image of the folder shows as the picture; a footnote's number
  ;; scrolls to it without touching the URL, which navigation reads
  (with-real-browser
    (is (= {:img true :checkbox true :strong "bold" :query "" :view true}
           (eval-on-served-page
            path "notes.md" "**bold** ![a cup](pic.svg)\n\n- [x] done\n\nA claim.[^1]\n\n[^1]: The source.\n"
            (str "new Promise(ok => { let step = 0, r = {}; const t = setInterval(() => {"
                 " const img = document.querySelector('#md-view img.md-img');"
                 " if (step === 0) { if (!img || !img.complete) return;"
                 "  r.img = img.naturalWidth > 0;"
                 "  r.checkbox = document.querySelector('#md-view li.task input').checked;"
                 "  r.strong = document.querySelector('#md-view strong').textContent;"
                 "  document.querySelector('#md-view .footnote-ref').click(); step = 1; return; }"
                 " clearInterval(t);"
                 " r.query = location.search + location.hash; r.view = !!document.getElementById('md-view');"
                 " ok(r); }, 100); })")
            :extra {"pic.svg" "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"><rect width=\"10\" height=\"10\"/></svg>"})))))

(deftest the-help-panel-opens
  ;; every section's text renders; a stray quote once broke one into code
  (with-real-browser
    (is (= {:help true :errors []}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {}}}"
            (str "new Promise(ok => { const errors = [];"
                 " window.addEventListener('error', e => errors.push(String(e.message)));"
                 " const t = setInterval(() => {"
                 " if (!document.getElementById('help-btn')) return; clearInterval(t);"
                 " document.dispatchEvent(new KeyboardEvent('keydown', {key: '?', bubbles: true}));"
                 " setTimeout(() => ok({help: !!document.getElementById('help-panel'), errors}), 200); }, 50); })"))))))

(deftest the-cursor-points-at-what-can-be-clicked
  ;; the one node sits at the canvas's centre once laid out; a corner is empty
  (with-real-browser
    (is (= {:node "pointer" :empty "grab" :panning "grabbing" :released "grab"}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {}}}"
            (str "new Promise(ok => { const t = setInterval(() => {"
                 " const c = document.getElementById('canvas'); if (!c) return;"
                 " const r = c.getBoundingClientRect();"
                 " const send = (type, x, y) => { c.dispatchEvent(new PointerEvent(type, {clientX: x, clientY: y, bubbles: true}));"
                 "  return getComputedStyle(c).cursor; };"
                 " const node = send('pointermove', r.left + r.width / 2, r.top + r.height / 2);"
                 " if (node !== 'pointer') return; clearInterval(t);"
                 " const empty = send('pointermove', r.left + 2, r.top + 2);"
                 " const panning = send('pointerdown', r.left + 2, r.top + 2);"
                 " ok({node, empty, panning, released: send('pointerup', r.left + 2, r.top + 2)}); }, 50); })"))))))

(deftest doc-text-has-the-text-cursor
  ;; the doc sits inside #canvas-wrap; the canvas's grab hand stays the
  ;; canvas's, even while the text is pressed to select it
  (with-real-browser
    (is (= {:text "auto" :pressed "auto"}
           (eval-on-served-page
            path "notes.md" "# Notes\n\nsome text\n"
            (str "new Promise(ok => { const t = setInterval(() => {"
                 " const p = document.querySelector('#md-view p'); if (!p) return; clearInterval(t);"
                 " const text = getComputedStyle(p).cursor;"
                 " p.dispatchEvent(new PointerEvent('pointerdown', {bubbles: true}));"
                 " ok({text, pressed: getComputedStyle(p).cursor}); }, 50); })"))))))

(deftest your-theme-outlives-the-port
  ;; localStorage is per origin and every run picks a random port: the
  ;; choice has to live on the server
  (with-real-browser
    (let [home (fs/create-temp-dir {:prefix "prefs-home"})]
      (try
        (is (= "dark"
               (eval-on-served-page
                path "g.edn" "{:nodes {:a {}}}"
                (str "new Promise(ok => { const t = setInterval(async () => {"
                     " const s = document.getElementById('theme-select');"
                     " if (!s) return; clearInterval(t);"
                     " s.value = 'dark'; s.dispatchEvent(new Event('change', {bubbles: true}));"
                     " for (let i = 0; i < 50; i++) {"
                     "  const p = await (await fetch('api/prefs')).json();"
                     "  if (p.theme) return ok(p.theme);"
                     "  await new Promise(r => setTimeout(r, 100)); }"
                     " ok(null); }, 50); })")
                :home home)))
        (is (= {:value "dark" :bg "#111827"}
               (eval-on-served-page
                path "g.edn" "{:nodes {:a {}}}"
                (str "new Promise(ok => { let n = 0; const t = setInterval(() => {"
                     " const s = document.getElementById('theme-select');"
                     " if (!(s && s.value === 'dark') && ++n < 100) return; clearInterval(t);"
                     " ok({value: s && s.value, bg: getComputedStyle(document.documentElement)"
                     ".getPropertyValue('--bg').trim()}); }, 50); })")
                :home home)))
        (finally (fs/delete-tree home))))))

(deftest vi-mode-edits-and-saves-a-doc
  ;; the vi button turns vi keys on (a choice kept on the server): normal
  ;; mode shows a block caret, dw deletes, the status line names pending
  ;; keys and the mode, only insert mode lets a paste in, :w saves
  (with-real-browser
    (is (= {:block [0 1] :pending "d" :text "bar baz\n" :insert "-- INSERT --" :normal "\u00a0"
            :paste-in-insert true :paste-in-normal false :saved true :pref "on"}
           (eval-on-served-page
            path "notes.md" "foo bar baz\n"
            (str "new Promise(ok => { let step = 0; const r = {}; const t = setInterval(async () => {"
                 " const key = (el, k) => el.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true, cancelable: true}));"
                 " const status = () => document.querySelector('.md-vim').textContent;"
                 " if (step === 0) { const b = document.querySelector('.md-mode'); if (!b) return; b.click(); step = 1; return; }"
                 " if (step === 1) { const v = document.querySelector('.md-vi'); if (!v) return; v.click(); step = 2; return; }"
                 " clearInterval(t);"
                 " const ta = document.getElementById('md-text');"
                 " r.block = [ta.selectionStart, ta.selectionEnd];"
                 " key(ta, 'd'); r.pending = status();"
                 " key(ta, 'w'); r.text = ta.value;"
                 " const paste = () => ta.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertFromPaste', data: 'x', bubbles: true, cancelable: true}));"
                 " key(ta, 'i'); r.insert = status(); r['paste-in-insert'] = paste();"
                 " key(ta, 'Escape'); r.normal = status(); r['paste-in-normal'] = paste();"
                 " for (const k of [':', 'w', 'Enter']) key(ta, k);"
                 " r.saved = false;"
                 " for (let i = 0; i < 50 && !r.saved; i++) {"
                 "  const d = await (await fetch('api/text?path=notes.md')).json();"
                 "  r.saved = d.text === 'bar baz\\n';"
                 "  if (!r.saved) await new Promise(res => setTimeout(res, 100)); }"
                 " r.pref = (await (await fetch('api/prefs')).json()).vi;"
                 " ok(r); }, 50); })"))))))

(deftest format-tidies-the-text-and-undoes
  ;; Format, in edit mode only, tidies the text; the browser's undo takes
  ;; it back, and in vi mode u does
  (with-real-browser
    (let [raw "#  Title\ntext   \n* a\n* b"
          tidy "# Title\n\ntext  \n- a\n- b\n"]
      (is (= {:read-has false :formatted tidy :dirty true :undone raw :vi tidy :vi-undone raw}
             (eval-on-served-page
              path "notes.md" raw
              (str "new Promise(ok => { let step = 0; const r = {}; const t = setInterval(() => {"
                   " const key = (el, k) => el.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true, cancelable: true}));"
                   " const fmt = () => document.querySelector('.md-format');"
                   " if (step === 0) { const b = document.querySelector('.md-mode'); if (!b) return;"
                   "  r['read-has'] = !!fmt(); b.click(); step = 1; return; }"
                   " clearInterval(t); const ta = document.getElementById('md-text');"
                   " fmt().click(); r.formatted = ta.value; r.dirty = !!document.querySelector('.md-dirty');"
                   " ta.focus(); document.execCommand('undo'); r.undone = ta.value;"
                   " document.querySelector('.md-vi').click();"
                   " fmt().click(); r.vi = ta.value;"
                   " key(ta, 'u'); r['vi-undone'] = ta.value; ok(r); }, 50); })")))))))

(deftest vi-moves-scroll-the-text
  ;; setting the textarea's selection doesn't scroll it: G must, gg back
  (with-real-browser
    (is (= {:end true :top 0}
           (eval-on-served-page
            path "notes.md" (str/join "\n" (map #(str "line " %) (range 300)))
            (str "new Promise(ok => { let step = 0; const t = setInterval(() => {"
                 " const key = (el, k) => el.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true, cancelable: true}));"
                 " if (step === 0) { const b = document.querySelector('.md-mode'); if (!b) return; b.click(); step = 1; return; }"
                 " if (step === 1) { const v = document.querySelector('.md-vi'); if (!v) return; v.click(); step = 2; return; }"
                 " clearInterval(t); const ta = document.getElementById('md-text');"
                 " key(ta, 'G'); const end = ta.scrollTop >= ta.scrollHeight - ta.clientHeight - 2;"
                 " key(ta, 'g'); key(ta, 'g'); ok({end, top: ta.scrollTop}); }, 50); })"))))))

(deftest the-doc-text-is-spellchecked-and-colored-underneath
  ;; the textarea's text is transparent over #md-hl, the same text
  ;; colored: line for line, wrapped alike, scrolled with it, retyped
  (with-real-browser
    (let [long-line (str/join " " (repeat 40 "wrapping\twords"))
          text (str "# Title\n\nSome `code` and [a link](g.edn).\n" long-line "\n"
                    (str/join "\n" (map #(str "line " %) (range 200))) "\n")]
      (is (= {:spellcheck true :color "rgba(0, 0, 0, 0)" :same true :heading "# Title"
              :wraps true :scrolled true :retyped "## New"}
             (eval-on-served-page
              path "notes.md" text
              (str "new Promise(ok => { let step = 0; const t = setInterval(async () => {"
                   " const frame = () => new Promise(r => requestAnimationFrame(() => setTimeout(r, 0)));"
                   " if (step === 0) { const b = document.querySelector('.md-mode'); if (!b) return; b.click(); step = 1; return; }"
                   " if (step !== 1) return; step = 2; clearInterval(t);"
                   " const ta = document.getElementById('md-text'), hl = () => document.getElementById('md-hl');"
                   " const r = {spellcheck: ta.spellcheck, color: getComputedStyle(ta).color};"
                   " r.same = [...hl().children].map(d => d.textContent.replace(/\\u200b/g, '')).join('\\n') === ta.value;"
                   " r.heading = hl().querySelector('.hl-heading').textContent;"
                   " await frame();"
                   " r.wraps = hl().scrollHeight === ta.scrollHeight && hl().clientWidth === ta.clientWidth;"
                   " ta.scrollTop = 500; ta.dispatchEvent(new Event('scroll'));"
                   " r.scrolled = ta.scrollTop > 0 && hl().scrollTop === ta.scrollTop;"
                   " ta.value = '## New\\n' + ta.value; ta.dispatchEvent(new Event('input', {bubbles: true}));"
                   " await frame();"
                   " r.retyped = hl().querySelector('.hl-heading').textContent;"
                   " ok(r); }, 50); })")))))))

(deftest the-layouting-indicator-shows-while-elk-runs
  ;; the page lays out in its ELK worker — it holds no engine of its
  ;; own; a re-layout shows the indicator until the new layout is there
  (with-real-browser
    (is (= {:worker true :indicator ["+" "-"] :layouting false}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {} :b {}} :edges {[:a :b] {:direction :->}}}"
            (str "(async () => {"
                 " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                 " const app = await import('./js/simpleviz/app.mjs');"
                 " for (let i = 0; i < 100 && !app.state.val.scene; i++) await sleep(100);"
                 " const seen = [];"
                 " new MutationObserver(() => { const has = !!document.getElementById('layouting');"
                 "   if (seen[seen.length - 1] !== (has ? '+' : '-')) seen.push(has ? '+' : '-'); })"
                 "   .observe(document.body, {childList: true, subtree: true});"
                 " await app.relayout_BANG_(true); await sleep(100);"
                 " const worker = performance.getEntriesByType('resource').some(e => e.name.endsWith('/vendor/elk-worker.min.js'));"
                 " return {worker, indicator: seen, layouting: app.state.val.layouting};"
                 "})()"))))))

(deftest vi-line-moves-keep-the-caret-line-at-the-edge-of-the-view
  ;; once the gutter has measured the text, k and j lay out only the
  ;; caret's line: scrolling up puts that line at the view's top edge,
  ;; scrolling down at its bottom edge; each move goes a view and more
  (with-real-browser
    (is (= {:fast true :up true :down true}
           (eval-on-served-page
            path "notes.md" (str/join "\n" (map #(str "line " %) (range 300)))
            (str "new Promise(ok => { let step = 0; const t = setInterval(async () => {"
                 " const key = (el, k) => el.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true, cancelable: true}));"
                 " const frame = () => new Promise(r => requestAnimationFrame(() => setTimeout(r, 0)));"
                 " if (step === 0) { const b = document.querySelector('.md-mode'); if (!b) return; b.click(); step = 1; return; }"
                 " if (step === 1) { const v = document.querySelector('.md-vi'); if (!v) return; v.click(); step = 2; return; }"
                 " if (step !== 2) return; step = 3; clearInterval(t);"
                 " const ta = document.getElementById('md-text'); const cs = getComputedStyle(ta);"
                 " const lh = parseFloat(cs.lineHeight), pad = parseFloat(cs.paddingTop);"
                 " const n = Math.ceil(ta.clientHeight / lh) + 5;"
                 " await frame(); await frame(); key(ta, 'G');"
                 " const line = () => ta.value.slice(0, ta.selectionStart).split('\\n').length - 1;"
                 " for (let i = 0; i < 2 * n; i++) key(ta, 'k');"
                 " const fast = document.getElementById('md-mirror').textContent.length < 20;"
                 " const top = pad + line() * lh - ta.scrollTop;"
                 " const up = line() === 299 - 2 * n && top >= 0 && top < lh;"
                 " for (let i = 0; i < n; i++) key(ta, 'j');"
                 " const below = ta.scrollTop + ta.clientHeight - (pad + (line() + 1) * lh);"
                 " ok({fast, up, down: line() === 299 - n && below >= 0 && below < lh}); }, 50); })"))))))

(deftest manual-layout-places-and-drags
  ;; ✥ gives every top-level element a :pos; dragging one moves it by
  ;; whole grid cells and writes its new cell
  (with-real-browser
    (let [r (eval-on-served-page
             path "g.edn" "{:nodes {:a {} :b {}} :edges {[:a :b] {:direction :->}}}"
             (str "(async () => {"
                  " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                  " const until = async f => { for (let i = 0; i < 100; i++) { const v = await f(); if (v) return v; await sleep(100); } return null; };"
                  " const app = await import('./js/simpleviz/app.mjs'), cv = await import('./js/simpleviz/canvas.mjs');"
                  " const st = () => app.state.val;"
                  " const pos = (src, id) => { const m = src.match(new RegExp(':' + id + ' \\\\{:pos \\\\[(\\\\d+) (\\\\d+)\\\\]')); return m && [+m[1], +m[2]]; };"
                  " const source = async () => (await fetch('api/source')).text();"
                  " await until(() => st().scene && document.getElementById('arrange-btn'));"
                  " document.getElementById('arrange-btn').click();"
                  " const s1 = await until(async () => { const s = await source(); return pos(s, 'a') && pos(s, 'b') && s; });"
                  " await until(() => st().placed && Object.values(st().graph.nodes).every(n => n.pos));"
                  " const a = st().scene.items.find(i => i.id === 'n:a');"
                  " const wrap = document.getElementById('canvas-wrap'), rect = wrap.getBoundingClientRect();"
                  " const p = cv.to_screen(a.x + a.w / 2, a.y + a.h / 2), k = cv.view.k;"
                  " const ev = (type, x, y) => wrap.dispatchEvent(new PointerEvent(type, {clientX: rect.left + x, clientY: rect.top + y, bubbles: true, pointerId: 7}));"
                  " ev('pointerdown', p.x, p.y); ev('pointermove', p.x + 100 * k, p.y + 60 * k); ev('pointerup', p.x + 100 * k, p.y + 60 * k);"
                  " const before = pos(s1, 'a');"
                  " const s2 = await until(async () => { const s = await source(); const q = pos(s, 'a'); return q && (q[0] !== before[0] || q[1] !== before[1]) && s; });"
                  " return {placed: !!(pos(s1, 'a') && pos(s1, 'b')), moved: s2 ? [pos(s2, 'a')[0] - before[0], pos(s2, 'a')[1] - before[1]] : null,"
                  "         b: s2 && pos(s2, 'b').join(' ') === pos(s1, 'b').join(' ')};"
                  "})()"))]
      (is (= {:placed true :moved [5 3] :b true} r)))))

(deftest manual-layout-drags-inside-a-box
  ;; with ✥ on, a press on a node inside a box drags that node: letting
  ;; go writes its cell inside the box, and the cell of what else the box
  ;; holds, in one edit; the box stays where it was
  (with-real-browser
    (let [r (eval-on-served-page
             path "g.edn" "{:nodes {:a {} :b {} :c {}} :edges {[:a :b] {:direction :->} [:b :c] {:direction :->}} :boxes {:x {:components [:b :c]}}}"
             (str "(async () => {"
                  " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                  " const until = async f => { for (let i = 0; i < 100; i++) { const v = await f(); if (v) return v; await sleep(100); } return null; };"
                  " const app = await import('./js/simpleviz/app.mjs'), cv = await import('./js/simpleviz/canvas.mjs'), manual = await import('./js/simpleviz/manual.mjs');"
                  " const st = () => app.state.val;"
                  " const pos = (src, id) => { const m = src.match(new RegExp(':' + id + ' \\\\{(?:[^}]*\\\\s)?:pos \\\\[(\\\\d+) (\\\\d+)\\\\]')); return m && [+m[1], +m[2]]; };"
                  " const source = async () => (await fetch('api/source')).text();"
                  " await until(() => st().scene && document.getElementById('arrange-btn'));"
                  " document.getElementById('arrange-btn').click();"
                  " const s1 = await until(async () => { const s = await source(); return pos(s, 'a') && pos(s, 'x') && s; });"
                  " await until(() => st().placed && st().graph.nodes.a.pos);"
                  " const start = manual.frame(st().placed, 'n:b').cell;"
                  " const b = st().scene.items.find(i => i.id === 'n:b');"
                  " const wrap = document.getElementById('canvas-wrap'), rect = wrap.getBoundingClientRect();"
                  " const p = cv.to_screen(b.x + b.w / 2, b.y + b.h / 2), k = cv.view.k;"
                  " const ev = (type, x, y) => wrap.dispatchEvent(new PointerEvent(type, {clientX: rect.left + x, clientY: rect.top + y, bubbles: true, pointerId: 7}));"
                  " ev('pointerdown', p.x, p.y); ev('pointermove', p.x + 100 * k, p.y + 60 * k); ev('pointerup', p.x + 100 * k, p.y + 60 * k);"
                  " const s2 = await until(async () => { const s = await source(); return pos(s, 'b') && pos(s, 'c') && s; });"
                  " return {moved: s2 ? [pos(s2, 'b')[0] - start[0], pos(s2, 'b')[1] - start[1]] : null,"
                  "         c: !!(s2 && pos(s2, 'c')), x: s2 && pos(s2, 'x').join(' ') === pos(s1, 'x').join(' ')};"
                  "})()"))]
      (is (= {:moved [5 3] :c true :x true} r)))))

(deftest manual-layout-drags-an-edge-end-along-a-side
  ;; a, b and c in a row: a→c runs over b, its ends on a→b's and b→c's.
  ;; With ✥ on, a press on the shared end at a takes the edge drawn last,
  ;; a→c; dragged under a it writes :ends, and a→c then runs under b
  (with-real-browser
    (let [r (eval-on-served-page
             path "g.edn" "{:nodes {:a {:pos [0 0]} :b {:pos [10 0]} :c {:pos [20 0]}}\n :edges {[:a :b] {} [:b :c] {} [:a :c] nil}}"
             (str "(async () => {"
                  " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                  " const until = async f => { for (let i = 0; i < 100; i++) { const v = await f(); if (v) return v; await sleep(100); } return null; };"
                  " const app = await import('./js/simpleviz/app.mjs'), cv = await import('./js/simpleviz/canvas.mjs');"
                  " const st = () => app.state.val;"
                  " const source = async () => (await fetch('api/source')).text();"
                  " await until(() => st().scene && st().placed && document.getElementById('arrange-btn'));"
                  " document.getElementById('arrange-btn').click();"
                  " await until(() => document.getElementById('arrange-btn').classList.contains('on'));"
                  " const ac = () => st().graph.edges.find(e => e.attrs.nodes.join(' ') === 'a c');"
                  " const line = () => st().placed.edges.find(e => e.id === ac().id).sections[0];"
                  " const a = st().scene.items.find(i => i.id === 'n:a');"
                  " const from = line().startPoint;"
                  " const wrap = document.getElementById('canvas-wrap'), rect = wrap.getBoundingClientRect();"
                  " const p = cv.to_screen(from.x, from.y), q = cv.to_screen(a.x + 23, a.y + a.h + 5);"
                  " const ev = (type, x, y) => wrap.dispatchEvent(new PointerEvent(type, {clientX: rect.left + x, clientY: rect.top + y, bubbles: true, pointerId: 7}));"
                  " ev('pointerdown', p.x, p.y); ev('pointermove', (p.x + q.x) / 2, (p.y + q.y) / 2); ev('pointermove', q.x, q.y); ev('pointerup', q.x, q.y);"
                  " const s = await until(async () => { const s = await source(); return s.includes(':ends') && s; });"
                  " await until(() => ac().ends && ac().ends['n:a']);"
                  " const l = await until(() => line().startPoint.y === a.y + a.h && line());"
                  ;; a ring on each end of the three edges, the moved one too
                  " const rings = (cv.handles.val || []).length;"
                  " const ringed = (cv.handles.val || []).some(h => h.x === l.startPoint.x && h.y === l.startPoint.y);"
                  ;; auto forgets the ends along with the cells
                  " window.confirm = () => true;"
                  " document.getElementById('auto-btn').click();"
                  " const s2 = await until(async () => { const s = await source(); return !s.includes(':pos') && s; });"
                  " return {source: s, starts: from.y === a.y + a.h / 2,"
                  "         under: !!l && l.bendPoints.length === 2 && l.bendPoints.every(b => b.y > a.y + a.h),"
                  "         rings, ringed, auto: s2};"
                  "})()"))]
      (is (= {:source "{:nodes {:a {:pos [0 0]} :b {:pos [10 0]} :c {:pos [20 0]}}\n :edges {[:a :b] {} [:b :c] {} [:a :c] {:ends [[:bottom 20] nil]}}}"
              :starts true :under true :rings 6 :ringed true
              :auto "{:nodes {:a {} :b {} :c {}}\n :edges {[:a :b] {} [:b :c] {} [:a :c] {}}}"}
             r)))))

(deftest select-mode-copies-cuts-and-pastes
  ;; s s and a click select, y y copies, p p pastes with a -1; s r spans a
  ;; rectangle; s a then x x cuts everything, and p p brings it back.
  ;; The page's clipboard is a stand-in: headless Chrome asks permission.
  (with-real-browser
    (let [r (eval-on-served-page
             path "g.edn" "{:nodes {:a {:name \"A\"} :b nil :c nil}\n :edges {[:a :b] {:direction :->}}\n :boxes {:grp {:components [:b]}}}"
             (str "(async () => {"
                  " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                  " const until = async f => { for (let i = 0; i < 100; i++) { const v = await f(); if (v) return v; await sleep(100); } return null; };"
                  " let clip = '';"
                  " delete window.ClipboardItem;"
                  " Object.defineProperty(navigator, 'clipboard', {value: {writeText: async t => { clip = t; }, readText: async () => clip}});"
                  " const app = await import('./js/simpleviz/app.mjs'), cv = await import('./js/simpleviz/canvas.mjs');"
                  " const st = () => app.state.val;"
                  " const key = k => document.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"
                  " const keys = ks => ks.split(' ').forEach(key);"
                  " const source = async () => (await fetch('api/source')).text();"
                  " const ids = () => [...st().multi.ids].sort().join(' ');"
                  " await until(() => st().scene);"
                  " keys('s s');"
                  " const a = st().scene.items.find(i => i.id === 'n:a'), p = cv.to_screen(a.x + a.w / 2, a.y + a.h / 2);"
                  " const canvas = document.getElementById('canvas'), rect = canvas.getBoundingClientRect();"
                  " canvas.dispatchEvent(new MouseEvent('click', {clientX: rect.left + p.x, clientY: rect.top + p.y, bubbles: true}));"
                  " const picked = ids();"
                  " keys('y y');"
                  " const copied = await until(() => clip);"
                  " const ended = st().multi === null;"
                  " keys('p p');"
                  " const pasted = await until(async () => { const s = await source(); return s.includes(':a-1') && s; });"
                  " await until(() => st().scene.items.some(i => i.id === 'n:a-1'));"
                  " keys('s r');"
                  " const wrap = document.getElementById('canvas-wrap'), wr = wrap.getBoundingClientRect();"
                  " const sc = st().scene, tl = cv.to_screen(-10, -10), br = cv.to_screen(sc.width + 10, sc.height + 10);"
                  " const ev = (type, x, y) => wrap.dispatchEvent(new PointerEvent(type, {clientX: wr.left + x, clientY: wr.top + y, bubbles: true, pointerId: 7}));"
                  " ev('pointerdown', tl.x, tl.y); ev('pointermove', br.x, br.y); ev('pointerup', br.x, br.y);"
                  " const spanned = ids();"
                  " key('Escape');"
                  " const escaped = st().multi === null;"
                  " keys('s a'); keys('x x');"
                  " const emptied = await until(async () => { const s = await source(); return !s.includes(':a') && s; });"
                  " keys('p p');"
                  " const back = await until(async () => { const s = await source(); return s.includes(':a-1 {:name \"A-1\"}') && s.includes(':grp') && s; });"
                  " return {picked, copied, ended, pasted: pasted && pasted.includes(':a-1 {:name \"A-1\"}'), spanned, escaped,"
                  "         emptied: !!emptied, back: !!back && !back.includes(':a-2')};"
                  "})()"))]
      (is (= {:picked "n:a" :copied "{:nodes {:a {:name \"A\"}}}\n" :ended true :pasted true
              :spanned "b:grp n:a n:a-1 n:b n:c" :escaped true :emptied true :back true}
             r)))))

(deftest c-b-and-c-n-turn-a-node-into-a-box-and-back
  ;; #246: the element stays selected under its new kind, so c n right
  ;; after c b undoes the change without another click
  (with-real-browser
    (let [r (eval-on-served-page
             path "g.edn" "{:nodes {:api {:name \"API\"} :db nil}\n :edges {[:api :db] {:direction :->}}\n :boxes {:back {:components [:api :db]}}}"
             (str "(async () => {"
                  " const sleep = ms => new Promise(res => setTimeout(res, ms));"
                  " const until = async f => { for (let i = 0; i < 100; i++) { const v = await f(); if (v) return v; await sleep(100); } return null; };"
                  " const app = await import('./js/simpleviz/app.mjs'), cv = await import('./js/simpleviz/canvas.mjs');"
                  " const st = () => app.state.val;"
                  " const key = k => document.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"
                  " const keys = ks => ks.split(' ').forEach(key);"
                  " const source = async () => (await fetch('api/source')).text();"
                  " const sel = () => st().selected && st().selected['elk-id'];"
                  " await until(() => st().scene);"
                  " const a = st().scene.items.find(i => i.id === 'n:api'), p = cv.to_screen(a.x + a.w / 2, a.y + a.h / 2);"
                  " const canvas = document.getElementById('canvas'), rect = canvas.getBoundingClientRect();"
                  " canvas.dispatchEvent(new MouseEvent('click', {clientX: rect.left + p.x, clientY: rect.top + p.y, bubbles: true}));"
                  " const first = sel();"
                  " keys('c b');"
                  " const boxed = await until(async () => { const s = await source(); return s.includes(':api {:name \"API\" :components []}') && s; });"
                  " const asBox = await until(() => sel() === 'b:api' && st().scene.items.some(i => i.id === 'b:api'));"
                  " keys('c n');"
                  " const back = await until(async () => { const s = await source(); return !s.includes(':components []') && s; });"
                  " const asNode = await until(() => sel() === 'n:api' && st().scene.items.some(i => i.id === 'n:api'));"
                  " return {first, boxed: !!boxed, asBox: !!asBox, back: !!back && back.includes(':api {:name \"API\"}'),"
                  "         edge: !!back && back.includes('[:api :db] {:direction :->}'), asNode: !!asNode};"
                  "})()"))]
      (is (= {:first "n:api" :boxed true :asBox true :back true :edge true :asNode true} r)))))

;; --- pictures in nodes, and videos ------------------------------------

(defn- clip [] (fs/read-all-bytes "test/fixtures/clip.webm"))

(defn- square-svg
  "A picture of one color, w x h."
  [color w h]
  (str "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"" w "\" height=\"" h "\">"
       "<rect width=\"100%\" height=\"100%\" fill=\"" color "\"/></svg>"))

(def ^:private helpers-js
  (str " const sleep = ms => new Promise(res => setTimeout(res, ms));"
       " const until = async f => { for (let i = 0; i < 80; i++) { const v = await f(); if (v) return v; await sleep(100); } return null; };"
       " const $ = s => document.querySelector(s);"
       " const key = k => document.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"))

(deftest a-node-shows-its-image-and-a-changed-one
  ;; the picture sizes the node and is painted in it; written again, with
  ;; the graph file untouched, the new one shows
  (with-real-browser
    (is (= {:size [60 40] :color [255 0 0] :after [100 80] :after-color [0 0 255] :svg true}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {:image \"pic.svg\"}}}"
            (str "(async () => {" helpers-js
                 " const app = await import('./js/simpleviz/app.mjs'), cv = await import('./js/simpleviz/canvas.mjs');"
                 " const item = () => app.state.val.scene && app.state.val.scene.items.find(i => i.id === 'n:a');"
                 " const size = () => item() && item().picture && [item().picture.w, item().picture.h];"
                 " const color = async () => { await sleep(1000); const i = item(), c = document.getElementById('canvas');"
                 "  const p = cv.to_screen(i.x + i.w / 2, i.y + 20), d = window.devicePixelRatio || 1;"
                 "  return [...c.getContext('2d').getImageData(p.x * d, p.y * d, 1, 1).data].slice(0, 3); };"
                 " const r = {}; r.size = await until(size); r.color = await color();"
                 " r.svg = cv.export_svg(app.state.val.scene, []).includes('href=\"data:image/svg+xml;base64,');"
                 " await fetch('api/create', {method: 'POST', headers: {'Content-Type': 'application/json'},"
                 "  body: JSON.stringify({file: 'new', path: 'ready.edn'})});"
                 " r.after = await until(() => { const s = size(); return s && s[0] === 100 && s; }); r['after-color'] = await color();"
                 " return r; })()")
            :extra {"pic.svg" (square-svg "#f00" 60 40)}
            ;; once the page has seen the first picture, and says so
            :later (fn [dir]
                     (loop [tries 90]
                       (when (and (pos? tries) (not (fs/exists? (fs/path dir "ready.edn"))))
                         (Thread/sleep 100)
                         (recur (dec tries))))
                     (spit (str (fs/path dir "pic.svg")) (square-svg "#00f" 100 80))))))))

(deftest an-image-the-browser-cannot-read-warns
  (with-real-browser
    (is (= {:picture false :warning true}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {:image \"pic.png\"}}}"
            (str "(async () => {" helpers-js
                 " const app = await import('./js/simpleviz/app.mjs');"
                 " await until(() => app.state.val.scene);"
                 " return {picture: !!app.state.val.scene.items[0].picture,"
                 "  warning: $('#banner').textContent.includes('node \"a\": :image \"pic.png\" is not a picture the browser shows')}; })()")
            :extra {"pic.png" "no picture"})))))

(deftest following-a-ref-to-a-video-plays-it
  ;; over the page, seekable (the server answers ranges), its keys its
  ;; own; Esc closes it and the graph is as it was
  (with-real-browser
    (is (= {:src "api/file?path=clip.webm" :duration 3 :seeked 2 :focused true :chord nil :closed true
            :query "" :gone "No such video, or not one the browser plays."}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {:ref \"clip.webm\"} :b {:ref \"gone.webm\"}}}"
            (str "(async () => {" helpers-js
                 " const app = await import('./js/simpleviz/app.mjs'), cv = await import('./js/simpleviz/canvas.mjs');"
                 " await until(() => app.state.val.scene);"
                 " const follow = async id => { const i = app.state.val.scene.items.find(i => i.id === id), p = cv.to_screen(i.x + i.w / 2, i.y + i.h / 2);"
                 "  const c = $('#canvas'), q = c.getBoundingClientRect();"
                 "  c.dispatchEvent(new MouseEvent('click', {clientX: q.left + p.x, clientY: q.top + p.y, bubbles: true}));"
                 "  await until(() => app.state.val.selected && app.state.val.selected['elk-id'] === id); key('f'); key('r'); };"
                 " const r = {}; await follow('n:a');"
                 " const v = await until(() => { const v = $('#player video'); return v && v.readyState >= 1 && v; });"
                 " r.src = v.getAttribute('src'); r.duration = Math.round(v.duration); r.focused = document.activeElement === v;"
                 " v.pause(); v.currentTime = 2; await until(() => !v.seeking && v.readyState >= 2); r.seeked = Math.round(v.currentTime);"
                 " key('f'); r.chord = app.state.val.chord || null;"
                 " key('Escape'); r.closed = !!(await until(() => !$('#player'))); r.query = location.search;"
                 " await follow('n:b'); r.gone = (await until(() => $('.player-error'))).textContent;"
                 " return r; })()")
            :extra {"clip.webm" (clip)})))))

(deftest an-md-page-plays-videos
  ;; ![..](x.webm) is the player in the text; a link opens it over the page
  (with-real-browser
    (is (= {:inline 3 :in-link false :player "api/file?path=clip.webm" :stayed true}
           (eval-on-served-page
            path "notes.md" "![a clip](clip.webm)\n\nOr [watch it](clip.webm).\n"
            (str "(async () => {" helpers-js
                 " const v = await until(() => { const v = $('#md-view video.md-video'); return v && v.readyState >= 1 && v; });"
                 " const r = {inline: Math.round(v.duration), 'in-link': !!v.closest('a')};"
                 " $('#md-view a.md-link').click();"
                 " r.player = (await until(() => $('#player video'))).getAttribute('src');"
                 " key('Escape'); await until(() => !$('#player')); r.stayed = !!$('#md-view') && location.search === '';"
                 " return r; })()")
            :extra {"clip.webm" (clip)})))))

(deftest a-slide-shows-a-video-beside-it
  ;; space on the video is its own, an arrow goes on
  (with-real-browser
    (is (= {:kind "video" :after-space "2" :after-arrow "3" :gone "gone.webm — no such video, or not one the browser plays"}
           (eval-on-served-page
            path "deck.md" "# T\n---\n> [clip](clip.webm)\n# A\n---\n> [gone](gone.webm)\n# B\n"
            (str "(async () => {" helpers-js
                 " const slide = () => new URLSearchParams(location.search).get('slide');"
                 " (await until(() => $('.md-present'))).click(); await until(() => $('#present-slide')); key('ArrowRight');"
                 " const v = await until(() => { const v = $('#present-side video'); return v && v.readyState >= 1 && v; });"
                 " const r = {kind: $('#present-side').className}; v.focus();"
                 " const on = k => v.dispatchEvent(new KeyboardEvent('keydown', {key: k, bubbles: true}));"
                 " on(' '); await sleep(300); r['after-space'] = slide();"
                 " on('ArrowRight'); await until(() => slide() === '3'); r['after-arrow'] = slide();"
                 " r.gone = (await until(() => $('.present-side-error'))).textContent; return r; })()")
            :extra {"clip.webm" (clip)})))))

;; --- sketches ------------------------------------------------------------

(def ^:private sketch-js
  (str helpers-js
       " const app = await import('./js/simpleviz/app.mjs'), cv = await import('./js/simpleviz/canvas.mjs');"
       " const st = () => app.state.val; await until(() => st().scene);"
       " const source = async () => (await fetch('api/source')).text();"
       " const open = async id => { const i = st().scene.items.find(i => i.id === id), p = cv.to_screen(i.x + i.w / 2, i.y + 30);"
       "  const c = $('#canvas'), q = c.getBoundingClientRect();"
       "  c.dispatchEvent(new MouseEvent('dblclick', {clientX: q.left + p.x, clientY: q.top + p.y, bubbles: true}));"
       "  return until(() => $('#sketch-canvas')); };"
       ;; a drag through points of the page, which is 400 wide here
       " const drag = (page, ...pts) => { const c = $('#sketch-canvas'), q = c.getBoundingClientRect(), a = cv.sketch_area(st().sketch.objs, page), k = q.width / a.w;"
       "  const ev = (t, [x, y]) => c.dispatchEvent(new PointerEvent(t, {clientX: q.left + (x - a.x) * k, clientY: q.top + (y - a.y) * k, bubbles: true, pointerId: 1, button: 0}));"
       "  ev('pointerdown', pts[0]); pts.slice(1).forEach(p => ev('pointermove', p)); ev('pointerup', pts[pts.length - 1]); };"))

(deftest a-sketch-is-drawn-moved-and-undone
  (with-real-browser
    (is (= {:empty [] :drawn [10 20 100 50] :moved [40 60] :resized [160 90] :text true :undone [100 50] :closed true :size [88 102]}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {:name \"a\" :sketch [] :sketch-size [64 64]}}}"
            (str "(async () => {" sketch-js " const P = [400, 400], r = {};"
                 " const saved = async f => until(async () => f(await source()));"
                 " const objs = () => st().sketch.objs;"
                 " await open('n:a'); r.empty = objs();"
                 " key('r'); drag(P, [10, 20], [60, 40], [110, 70]);"
                 " r.drawn = await saved(s => s.includes(':shape :rect :at [10 20] :size [100 50]') && [...objs()[0].at, ...objs()[0].size]);"
                 " drag(P, [50, 40], [60, 60], [80, 80]);"
                 " r.moved = await saved(s => s.includes(':at [40 60]') && objs()[0].at);"
                 " drag(P, [140, 110], [200, 150]);"
                 " r.resized = await saved(s => s.includes(':size [160 90]') && objs()[0].size);"
                 " const c = $('#sketch-canvas'), q = c.getBoundingClientRect(), k = q.width / 420;"
                 " c.dispatchEvent(new MouseEvent('dblclick', {clientX: q.left + 110 * k, clientY: q.top + 110 * k, bubbles: true}));"
                 " const t = await until(() => $('#sketch-text')); t.value = 'Log in'; t.dispatchEvent(new Event('input', {bubbles: true}));"
                 " t.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true}));"
                 " r.text = await saved(s => s.includes(':text \"Log in\"'));"
                 " const undo = () => document.dispatchEvent(new KeyboardEvent('keydown', {key: 'z', ctrlKey: true, bubbles: true}));"
                 " undo(); undo(); await saved(s => !s.includes('Log in') && s.includes(':size [100 50]')); r.undone = await until(() => objs()[0].size[0] === 100 && objs()[0].size);"
                 " key('Escape'); key('Escape'); r.closed = !!(await until(() => !$('#sketch')));"
                 " const i = st().scene.items[0]; r.size = [i.w, i.h]; return r; })()"))))))

(deftest an-area-selects-the-sketch-objects-inside-it
  (with-real-browser
    (is (= {:empty-spot [1 2] :moved [[0 0] [60 70] [130 70]] :pressed [1] :over [1 2] :tool "select"
            :shifted [2] :cancelled [2] :red [nil "#e03131" "#e03131"] :copies [3 4] :left 1}
           (eval-on-served-page
            path "g.edn" (str "{:nodes {:a {:name \"a\" :sketch-size [64 64] :sketch [{:shape :rect :at [0 0] :size [300 300]}"
                              " {:shape :rect :at [50 50] :size [40 40]} {:shape :rect :at [120 50] :size [40 40]}]}}}")
            (str "(async () => {" sketch-js
                 " const P = [400, 400], r = {}, at = () => st().sketch.objs.map(o => o.at), sel = () => [...st().sketch.sel];"
                 " const saved = async f => until(async () => f(await source()));"
                 " const ev = (t, [x, y], m) => { const c = $('#sketch-canvas'), q = c.getBoundingClientRect(), k = q.width / 420;"
                 "  c.dispatchEvent(new PointerEvent(t, {clientX: q.left + (x + 10) * k, clientY: q.top + (y + 10) * k, bubbles: true, pointerId: 1, button: 0, ...m})); };"
                 " await open('n:a');"
                 ;; from an empty spot, up and left
                 " drag(P, [350, 200], [100, 100], [20, 20]); r['empty-spot'] = sel();"
                 " drag(P, [60, 60], [65, 70], [70, 80]);"
                 " await saved(s => s.includes(':at [60 70]') && s.includes(':at [130 70]')); r.moved = at();"
                 ;; a click on one of them selects it alone
                 " drag(P, [70, 80]); r.pressed = sel();"
                 ;; the area tool starts on top of the large rectangle too
                 " key('s'); drag(P, [30, 30], [200, 200]); r.over = sel(); r.tool = st().sketch.tool;"
                 " ev('pointerdown', [70, 80], {shiftKey: true}); ev('pointerup', [70, 80], {shiftKey: true}); r.shifted = sel();"
                 " key('s'); ev('pointerdown', [30, 30], {shiftKey: true}); ev('pointermove', [200, 200], {shiftKey: true}); key('Escape');"
                 " ev('pointerup', [200, 200]); r.cancelled = sel();"
                 " ev('pointerdown', [30, 30], {shiftKey: true}); ev('pointermove', [110, 200], {shiftKey: true}); ev('pointerup', [110, 200], {shiftKey: true});"
                 " $('.swatch[title=red]').click(); await saved(s => s.split('#e03131').length === 3); r.red = st().sketch.objs.map(o => o.color ?? null);"
                 " key('d'); await until(() => st().sketch.objs.length === 5); r.copies = sel();"
                 " key('s'); drag(P, [30, 30], [250, 250]); key('Delete');"
                 " await saved(s => !s.includes('#e03131')); r.left = st().sketch.objs.length; return r; })()"))))))

(deftest a-synced-sketch-is-written-as-a-picture-and-follows
  ;; drawn at its own size, shown by the node that names the file, and
  ;; written again when the graph file changes
  (with-real-browser
    (is (= {:size [64 32] :red [224 49 49] :clear 0 :follows true :svg true}
           (eval-on-served-page
            path "g.edn" (str "{:nodes {:a {:sketch [{:shape :rect :at [0 53.125] :size [400 100] :color \"#e03131\"}] :sketch-size [64 32] :sync \"out/a.png\"}"
                              " :b {:sketch [{:shape :rect :at [10 10] :size [40 40]}] :sync \"out/b.svg\"}"
                              " :c {:image \"out/a.png\"}}}")
            (str "(async () => {" sketch-js
                 " const load = async () => { const resp = await fetch('api/file?path=out%2Fa.png'); if (!resp.ok) return null;"
                 "  const b = await createImageBitmap(await resp.blob()), c = new OffscreenCanvas(b.width, b.height), x = c.getContext('2d'); x.drawImage(b, 0, 0);"
                 "  return {size: [b.width, b.height], at: (px, py) => [...x.getImageData(px, py, 1, 1).data]}; };"
                 " const p = await until(load), r = {size: p.size, clear: p.at(32, 28)[3]}; r.red = p.at(32, 8).slice(0, 3);"
                 " await until(() => st().scene.items.some(i => i.id === 'n:c' && i.picture));"
                 " const post = ops => fetch('api/edit', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({file: 'new', ops})});"
                 " await post([{op: 'set-attr', section: 'nodes', id: 'a', attr: 'sketch', value: '[]', fallback: false}]);"
                 " r.follows = !!(await until(async () => { const p = await load(); return p && p.at(32, 8)[3] === 0; }));"
                 " r.svg = (await (await fetch('api/file?path=out%2Fb.svg')).text()).includes('stroke=');"
                 " return r; })()"))))))

(deftest a-sketch-takes-a-ratio-and-a-scale-in-place-of-pixels
  (with-real-browser
    (is (= {:before ["1:1" "" "64 × 64 px"] :wide [240 135] :huge [1366 768] :file [1920 1080] :upright [768 1366]
            :gone true :warnings []}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {:sketch [{:shape :rect :at [10 10] :size [300 100]}] :sketch-size [64 64] :sync \"a.png\"} :b {}} :edges {[:a :b] {}}}"
            (str "(async () => {" sketch-js
                 " const pick = (id, v) => { const s = $(id); s.value = v; s.dispatchEvent(new Event('change', {bubbles: true})); };"
                 " const shown = (w, h) => until(() => { const k = st().scene.items.find(i => i.id === 'n:a').sketch; return k.w === w && k.h === h && [k.w, k.h]; });"
                 " await open('n:a'); const r = {}, sc = $('#sketch-scale');"
                 " r.before = [$('#sketch-ratio').value, sc.value, sc.selectedOptions[0].textContent];"
                 " pick('#sketch-ratio', '16:9'); await until(async () => (await source()).includes(':sketch-ratio [16 9]'));"
                 " pick('#sketch-scale', 'medium'); r.wide = await shown(240, 135);"
                 " pick('#sketch-scale', 'huge'); r.huge = await shown(1366, 768);"
                 " r.file = await until(async () => { const resp = await fetch('api/file?path=a.png'); if (!resp.ok) return null;"
                 "  const b = await createImageBitmap(await resp.blob()); return b.width === 1920 && [b.width, b.height]; });"
                 " pick('#sketch-ratio', '9:16'); r.upright = await shown(768, 1366);"
                 " const src = await source(); r.gone = !src.includes('sketch-size') && src.includes(':sketch-scale :huge');"
                 " r.warnings = st().graph.warnings; return r; })()"))))))

(deftest several-sketch-objects-are-resized-together
  (with-real-browser
    (is (= {:resized [[20 20 80 40] [140 60 80 80]] :sel [0 1] :undone [[20 20 40 40] [80 60 40 80]]}
           (eval-on-served-page
            path "g.edn" (str "{:nodes {:a {:name \"a\" :sketch-ratio [1 1] :sketch [{:shape :rect :at [20 20] :size [40 40]}"
                              " {:shape :ellipse :at [80 60] :size [40 80]}]}}}")
            (str "(async () => {" sketch-js
                 " const P = [400, 400], r = {}, boxes = () => st().sketch.objs.map(o => [...o.at, ...o.size]);"
                 " await open('n:a'); key('s'); drag(P, [5, 5], [150, 150]);"
                 " drag(P, [120, 140], [180, 140], [220, 140]);"
                 " await until(async () => (await source()).includes(':size [80 80]')); r.resized = boxes(); r.sel = [...st().sketch.sel];"
                 " document.dispatchEvent(new KeyboardEvent('keydown', {key: 'z', ctrlKey: true, bubbles: true}));"
                 " await until(() => boxes()[1][2] === 40); r.undone = boxes(); return r; })()"))))))

(deftest a-sketch-zooms-and-draws-where-the-pointer-is
  (with-real-browser
    (is (= {:fixed true :zoomed true :drawn true :panned true :still 2 :middle true :all [nil "100%"] :keys ["150%" "100%"]}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {:name \"a\" :sketch-ratio [1 1] :sketch [{:shape :rect :at [300 300] :size [40 40]}]}}}"
            (str "(async () => {" sketch-js
                 " await open('n:a'); const c = $('#sketch-canvas'), r = {}, view = () => st().sketch.view, near = (a, b) => Math.abs(a - b) < 1.5;"
                 " const q = () => c.getBoundingClientRect(), whole = {x: -10, y: -10, w: 420, h: 420};"
                 " const at = (fx, fy) => { const a = view() ?? whole; return [a.x + fx * a.w, a.y + fy * a.h]; };"
                 " const ev = (t, fx, fy, m) => c.dispatchEvent(new PointerEvent(t, {clientX: q().left + fx * q().width, clientY: q().top + fy * q().height, bubbles: true, cancelable: true, pointerId: 1, button: 0, ...m}));"
                 " const before = at(.25, .25);"
                 " for (let i = 0; i < 10; i++) c.dispatchEvent(new WheelEvent('wheel', {deltaY: -100, clientX: q().left + .25 * q().width, clientY: q().top + .25 * q().height, bubbles: true, cancelable: true}));"
                 " r.fixed = near(at(.25, .25)[0], before[0]) && near(at(.25, .25)[1], before[1]); r.zoomed = view().w < 170;"
                 ;; a rectangle drawn lands on the page where the pointer was
                 " const p = at(.2, .2), p2 = at(.6, .5); key('r'); ev('pointerdown', .2, .2); ev('pointermove', .6, .5); ev('pointerup', .6, .5);"
                 " const o = await until(() => st().sketch.objs[1]); r.drawn = near(o.at[0], p[0]) && near(o.at[1], p[1]) && near(o.size[0], p2[0] - p[0]);"
                 " const x = view().x; key(' '); ev('pointerdown', .5, .5); ev('pointermove', .3, .5); ev('pointerup', .3, .5);"
                 " document.dispatchEvent(new KeyboardEvent('keyup', {key: ' ', bubbles: true}));"
                 " r.panned = near(view().x - x, .2 * view().w) && !st().sketch.grab; r.still = st().sketch.objs.length;"
                 " const y = view().y; ev('pointerdown', .5, .5, {button: 1}); ev('pointermove', .5, .4, {button: 1}); ev('pointerup', .5, .4, {button: 1}); r.middle = near(view().y - y, .1 * view().h);"
                 " const label = async () => { await sleep(60); return $('#sketch-zoom').textContent; };"
                 " key('0'); r.all = [view() ?? null, await label()]; key('+'); r.keys = [await label()]; key('-'); r.keys.push(await label());"
                 " return r; })()"))))))

(deftest an-export-writes-its-output-and-no-synced-sketch
  (when-let [path (:path (browser/find-browser))]
    (let [dir (fs/create-temp-dir {:prefix "sketch-export"})]
      (try
        (spit (str (fs/path dir "g.edn")) "{:nodes {:a {:sketch [{:shape :rect :at [0 0] :size [50 50] :color \"#e03131\"}] :sync \"a.png\"}}}")
        (let [{:keys [exit err]} @(p/process ["bb" "--config" (str proc-util/repo-root "/bb.edn") "export" "g.edn" "out.svg"]
                                                {:dir (str dir) :out :string :err :string :extra-env {"SIMPLEVIZ_BROWSER" path}})]
          (is (= 0 exit) err)
          (is (str/includes? (slurp (str (fs/path dir "out.svg"))) "#e03131"))
          (is (not (fs/exists? (fs/path dir "a.png")))))
        (finally (fs/delete-tree dir))))))

(deftest a-sketch-in-a-comparison-is-only-looked-at
  (with-real-browser
    (is (= {:ro true :tools false :objs 1}
           (eval-on-served-page
            path "g.edn" "{:nodes {:a {:sketch [{:shape :rect :at [10 10] :size [300 200]}]}}}"
            (str "(async () => {" sketch-js
                 " await open('n:a'); key('Delete'); drag([400, 300], [50, 50], [90, 90]); await sleep(400);"
                 " return {ro: st().sketch.ro, tools: !!$('.sketch-tools'), objs: st().sketch.objs.length}; })()")
            :extra {"g-next.edn" "{:nodes {:a {:sketch [{:shape :rect :at [10 10] :size [300 200]}]} :b {}}}"}
            :at "?compare=next")))))

(deftest a-pdf-page-with-a-chart-has-no-controls-and-fits
  ;; paper: no Table button to press, no scrollbar, the chart all visible
  (with-real-browser
    (is (= {:toggle "none" :bars 0 :over 0 :chart true}
           (eval-on-served-page
            path "deck.md" (str "# Sales\n\n| q | tea |\n|---|---:|\n| Q1 | 120 |\n| Q2 | 140 |\n\n"
                                "```simpleviz-chart-table\n{:kind :bar :x :a :y [:b] :title \"Tea\"}\n```\n")
            (str "(async () => { await window.simplevizExport({format: 'pdf'});"
                 " const s = document.querySelector('.print-slide'), c = s.querySelector('.chart-svg');"
                 " return {toggle: getComputedStyle(s.querySelector('.chart-toggle')).display,"
                 "  bars: s.offsetWidth - s.clientWidth, over: s.scrollHeight - s.clientHeight,"
                 "  chart: !!c && c.getBoundingClientRect().height > 200}; })()")
            :size browser/slide-size)))))

(deftest a-link-to-an-element-selects-it-in-the-graph-it-opens
  ;; graph.edn#api, then #api,db in the graph already beside the page —
  ;; both in boxes that start folded, as in any big graph — then one
  ;; that isn't there; a docked doc's link carries it in the URL
  (with-real-browser
    (let [many (apply str (for [i (range 510)] (str " :n" i " {}")))
          g (str "{:nodes {:api {:owner \"team-a\"} :db {:owner \"team-b\"}" many "}"
                 " :boxes {:outer {:components #{:inner}} :inner {:components #{:api}} :store {:components #{:db}}}"
                 " :edges {[:api :db] {:proto \"jdbc\"}}}")]
      (is (= {:node true :edge true :view true :missing "no node, box or edge gone in g.edn"}
             (eval-on-served-page
              path "notes.md" "[one](g.edn#api) [two](g.edn#db,api) [three](g.edn#gone)\n"
              (str "new Promise(ok => { let step = 0; const r = {}; const t = setInterval(() => {"
                   " const links = document.querySelectorAll('#md-view a.md-link');"
                   " const d = document.getElementById('details'), text = d ? d.textContent : '';"
                   " if (step === 0) { if (links.length < 3) return; links[0].click(); step = 1; return; }"
                   " if (step === 1) { if (!text.includes('team-a')) return; r.node = true; links[1].click(); step = 2; return; }"
                   " if (step === 2) { if (!text.includes('jdbc')) return; r.edge = true;"
                   "  r.view = location.search.includes('side=g.edn'); links[2].click(); step = 3; return; }"
                   " const b = document.querySelector('#banner .banner-text'); if (!b) return;"
                   " clearInterval(t); r.missing = b.textContent; ok(r); }, 50); })")
              :extra {"g.edn" g})))
      (is (= {:edge true}
             (eval-on-served-page
              path "g.edn" g
              (str "new Promise(ok => { const t = setInterval(() => {"
                   " const d = document.getElementById('details');"
                   " if (!d || !d.textContent.includes('jdbc')) return;"
                   " clearInterval(t); ok({edge: true}); }, 50); })")
              :at "?focus=%23api%2Cdb"))))))
