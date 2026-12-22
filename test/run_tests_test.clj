(ns run-tests-test
  (:require [clojure.test :refer [deftest is]]
            [run-tests]))

(deftest every-test-file-is-found
  (let [nss (run-tests/test-namespaces "test")]
    (is (some #{"run-tests-test"} nss))
    (is (not-any? #{"proc-util"} nss))))

(deftest the-plan-runs-each-namespace-once
  (let [nss (run-tests/test-namespaces "test")
        jobs (apply concat (run-tests/plan nss))]
    (doseq [n nss
            :let [shards (keep #(when (some #{n} (:nss %)) (:shard %)) jobs)
                  parts (second (first shards))]]
      (is (= (map #(vector % parts) (range parts)) (sort shards)) n))
    (is (= (set nss) (set (mapcat :nss jobs))))))

(deftest launcher-test-runs-alone-and-first
  (is (= [{:nss ["launcher-test"] :shard [0 1]}]
         (first (run-tests/plan ["browser-test" "launcher-test" "x-test"])))))

(deftest shards-cover-everything-once
  (doseq [size [0 1 2 7 57]]
    (is (= (range size)
           (sort (mapcat #(run-tests/shard [% 3] (range size)) (range 3)))))))
