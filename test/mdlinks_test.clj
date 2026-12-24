(ns mdlinks-test
  (:require [clojure.test :refer [deftest is testing]]
            [mdlinks]
            [simpleviz.mdlinks-cases :as cases]))

(deftest links-cases
  (doseq [[nm text want] cases/LINKS]
    (testing nm (is (= want (mdlinks/links text))))))

(deftest followable-cases
  (doseq [[d want] cases/FOLLOWABLE]
    (testing d (is (= want (mdlinks/followable? d))))))

(deftest unmatched-brackets-scan-in-linear-time
  ;; each [ once scanned to the end of the text: 4 s for these 8 KB
  (let [text (apply str (repeat 2000 "x[y\n"))
        t0 (System/nanoTime)]
    (is (= [] (mdlinks/links text)))
    (is (< (/ (- (System/nanoTime) t0) 1e6) 1000))))

(deftest dest-compare-cases
  (doseq [[raw want] cases/DEST_COMPARE]
    (testing raw (is (= want (mdlinks/dest-compare raw))))))

(deftest dest-step-cases
  (doseq [[raw want] cases/DEST_STEP]
    (testing raw (is (= want (mdlinks/dest-step raw))))))

(deftest element-ends-cases
  (doseq [[el want] cases/ELEMENT_ENDS]
    (testing el (is (= want (mdlinks/element-ends el))))))

(deftest quote-target-cases
  (doseq [[rest want] cases/QUOTE_TARGET]
    (testing rest (is (= want (mdlinks/quote-target rest))))))

(deftest fences-are-read-as-the-page-reads-them
  (is (= [{:line 2 :info "simpleviz-chart extra" :closed true :body ["a" "~~~"]}
          {:line 7 :info "" :closed false :body ["x"]}]
         (mdlinks/fences "text\n```simpleviz-chart extra \na\n~~~\n````\n``` a`b\n~~~\nx"))))
