(ns run-tests
  "Runs the Clojure tests as several bb processes at once: starting
  headless Chrome is most of the suite's time, and it waits, not computes."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :as t]))

(defn test-namespaces
  "The namespaces, as strings, of the *_test.clj files in `dir`, sorted."
  [dir]
  (sort (map #(-> (fs/file-name %) (str/replace #"\.clj$" "") (str/replace "_" "-"))
             (fs/glob dir "*_test.clj"))))

(defn plan
  "`namespaces` as rounds, each a list of jobs {:nss :shard [i n]} that run
  at the same time. launcher-test goes first, alone: its clean-all stops
  every simpleviz of this checkout, those of other tests too. A namespace
  not named here joins the last job."
  [namespaces]
  (let [slow [["browser-test" 3] ["export-test" 1]]
        present (set namespaces)
        others (remove (into #{"launcher-test"} (map first slow)) namespaces)]
    (->> [(when (present "launcher-test") [{:nss ["launcher-test"] :shard [0 1]}])
          (concat (for [[n shards] slow :when (present n), i (range shards)]
                    {:nss [n] :shard [i shards]})
                  (when (seq others) [{:nss (vec others) :shard [0 1]}]))]
         (filter seq))))

(defn shard
  "Every `n`th of `xs`, starting at the `i`th."
  [[i n] xs]
  (take-nth n (drop i xs)))

(defn- test-vars-of [ns-sym]
  (->> (vals (ns-interns ns-sym))
       (filter (comp :test meta))
       (sort-by (comp (juxt :line :name) meta))))

(defn run-job
  "Runs one job in this process: its test output, then its counters as EDN
  on the last line. Exits 1 on a failure."
  [job]
  (let [{:keys [nss] [i n] :shard} (edn/read-string job)
        syms (map symbol nss)]
    (apply require syms)
    (binding [t/*report-counters* (ref t/*initial-report-counters*)]
      (doseq [s syms]
        (println (str "\nTesting " s (when (< 1 n) (str " (part " (inc i) " of " n ")"))))
        (t/test-vars (shard [i n] (test-vars-of s))))
      (let [{:keys [fail error] :as counters} @t/*report-counters*]
        (println)
        (prn counters)
        (flush)
        (System/exit (if (zero? (+ fail error)) 0 1))))))

(defn- result
  "The counters a job printed last; nil when it died before that."
  [out]
  (try (let [m (edn/read-string (last (str/split-lines out)))]
         (when (map? m) m))
       (catch Exception _ nil)))

(defn- start [job]
  (let [began (System/nanoTime)
        proc (p/process {:out :string :err :out :shutdown p/destroy-tree}
                        "bb" "--config" "bb.edn" "-m" "run-tests/run-job" (pr-str job))]
    (future
      (let [{:keys [exit out]} @proc
            counters (result out)]
        ;; one println per job, so jobs' outputs don't mix
        (locking *out*
          (println (str out "-- " (str/join " " (:nss job)) ": "
                        (or counters "no result") ", exit " exit ", "
                        (quot (- (System/nanoTime) began) 1000000000) " s"))
          (flush))
        {:ok (and (zero? exit) (some? counters) (pos? (:test counters 0)))
         :counters counters}))))

(defn run-all
  "Runs every test namespace in test/; false when any job failed."
  []
  (let [results (doall (mapcat (fn [jobs] (mapv deref (mapv start jobs)))
                               (plan (test-namespaces "test"))))
        {:keys [test pass fail error]} (apply merge-with + (keep :counters results))]
    (println (str "\nRan " test " tests containing " (+ pass fail error) " assertions.\n"
                  fail " failures, " error " errors."))
    (every? :ok results)))
