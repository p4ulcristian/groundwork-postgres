(ns groundwork-postgres.history-test
  "The history: every change of a kept table's rows in row_changes, kept as
   written. The Postgres tests run when POSTGRES_TEST_PORT is set; they say
   they were skipped otherwise. Each starts from an empty database."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [groundwork-postgres.api :as postgres]
   [groundwork-postgres.test-settings :as test-settings]))

(def ^:private port test-settings/port)

(def ^:private history
  {:extra-columns [[:row-change/token-id :uuid]]
   :said-once     #{:shops}})

(defn- table [k columns decision]
  {:table k :history decision :columns columns :indexes [] :uniques [] :checks [] :references []
   :triggers [] :gates nil :on-change nil})

(def ^:private shops
  (table :shops [[:shop/id :uuid {:primary-key? true :default :random-uuid}] [:shop/name :string]] :kept))

(def ^:private prices
  (table :prices [[:price/shop-id :uuid {:primary-key? true}] [:price/sku :string {:primary-key? true}]
                  [:price/cents :int]] :kept))

(def ^:private visits
  (table :visits [[:visit/id :uuid {:primary-key? true :default :random-uuid}]] :its-own-log))

(def ^:private links
  (assoc (table :links [[:link/id :uuid {:primary-key? true}] [:link/token :string] [:link/title :string]] :kept)
         :history-leaves-out [:link/token]))

(deftest every-table-decides
  (let [tables (postgres/add-history history [shops prices visits])]
    (testing "row_changes joins the tables, its own log"
      (is (= [:shops :prices :visits :row-changes] (mapv :table tables)))
      (is (= :its-own-log (:history (last tables)))))
    (testing "a kept table gets the trigger, handed its primary key's columns in order"
      (is (= ["price__shop_id" "price__sku"]
             (:arguments (first (filter #(= "record_change" (:function %)) (:triggers (second tables))))))))
    (testing "a table left out gets none"
      (is (empty? (:triggers (nth tables 2))))))
  (testing "a table that says nothing stops it, named"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"visits"
                          (postgres/add-history history [shops (dissoc visits :history)]))))
  (testing "a kept table without a primary key stops it"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"primary key"
                          (postgres/add-history history [(table :notes [[:note/text :string]] :kept)]))))
  (testing "the columns left out follow the primary key, marked"
    (is (= ["link__id" "-link__token"]
           (:arguments (first (:triggers (first (postgres/add-history history [links]))))))))
  (testing "what is no column of the table, or its primary key, can't be left out"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":link/tokn"
                          (postgres/add-history history [(assoc links :history-leaves-out [:link/tokn])])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":link/id"
                          (postgres/add-history history [(assoc links :history-leaves-out [:link/id])]))))
  (testing "the settings are checked"
    (is (thrown? clojure.lang.ExceptionInfo (postgres/add-history {:extra-columns []} [shops])))))

(deftest the-functions-read-the-settings
  (let [[record kept] (postgres/history-functions history)]
    (is (= "public.record_change" (:name record)))
    (is (str/includes? (:sql record) "groundwork_postgres.change_token_id"))
    (is (str/includes? (:sql record) "row_change__token_id"))
    (is (str/includes? (:sql record) "ARRAY['shops']"))
    (is (= "public.row_changes_are_kept" (:name kept)))))

;; -----------------------------------------------------------------------------
;; Postgres

(defn- run-sql! [pool text]
  (postgres/run-statement! pool (postgres/make-query-from-sql-text "test" text) {}))

(defn- find-rows [pool text]
  (postgres/find-rows pool (postgres/make-query-from-sql-text "test" text) {}))

(defn- declared [tables]
  {:tables (mapv #(merge {:gates nil :on-change nil} %) (postgres/add-history history tables)) :extensions [] :provider-extensions []
   :functions (postgres/history-functions history) :views []})

(defn- with-empty-database [f]
  (let [pool (test-settings/start-pool! 4 10000)]
    (try
      (run-sql! pool "DROP SCHEMA IF EXISTS public CASCADE; CREATE SCHEMA public; DROP SCHEMA IF EXISTS groundwork_postgres CASCADE")
      @(:slow-part (postgres/migrate! pool (declared [shops prices visits links]) [] test-settings/migrate-options))
      (f pool)
      (finally (postgres/stop-pool! pool)))))

(defn- write! [pool naming sql]
  (postgres/run-in-transaction! pool {:read-only? false :log nil}
                                (fn [tx]
                                  (when naming (postgres/name-the-change! tx history naming))
                                  (run-sql! tx sql))))

(deftest every-change-of-a-kept-row-is-kept
  (if-not port
    (println "groundwork-postgres.history-test: skipped, POSTGRES_TEST_PORT is not set")
    (with-empty-database
      (fn [pool]
        (let [person (random-uuid) token (random-uuid)
              shop   "11111111-1111-4111-8111-111111111111"]
          (write! pool {:person-id person :why "shops/add!" :extra {:row-change/token-id token}}
                  (str "INSERT INTO shops VALUES ('" shop "', 'North')"))
          (write! pool nil (str "UPDATE shops SET shop__name = 'North' WHERE shop__id = '" shop "'"))
          (write! pool {:person-id person :why nil} (str "UPDATE shops SET shop__name = 'South' WHERE shop__id = '" shop "'"))
          (write! pool nil (str "INSERT INTO prices VALUES ('" shop "', 'rim', 500)"))
          (write! pool nil "INSERT INTO visits DEFAULT VALUES")
          (let [changes (postgres/find-history pool {:table :shops :row-keys [shop] :limit 10})]
            (testing "an insert and the update that changed something, newest first; the update that changed nothing is not"
              (is (= ["update" "insert"] (mapv :row-change/op changes))))
            (testing "who, why and the app's own column, as the write named them"
              (is (= [person person] (mapv :row-change/person-id changes)))
              (is (= ["edited by a person" "shops/add!"] (mapv :row-change/why changes)))
              (is (= [nil token] (mapv :row-change/token-id changes))))
            (testing "the row before and after"
              (is (= "North" (get-in (first changes) [:row-change/before :shop/name])))
              (is (= "South" (get-in (first changes) [:row-change/after :shop/name])))))
          (testing "a write that names nobody is by the system; a key of several columns joined by a comma"
            (is (= [{:row-change/why "by the system" :row-change/row-key (str shop ",rim")}]
                   (mapv #(select-keys % [:row-change/why :row-change/row-key])
                         (postgres/find-history pool {:table :prices :row-keys [(str shop ",rim")] :limit 10})))))
          (testing "a table left out keeps nothing"
            (is (= [] (find-rows pool "SELECT * FROM row_changes WHERE row_change__table = 'visits'"))))
          (testing "a credential's column is never copied; a change of it alone is still told"
            (run-sql! pool (str "INSERT INTO links VALUES ('" shop "', 'sesame-1', 'Order 7')"))
            (run-sql! pool "UPDATE links SET link__token = 'sesame-2'")
            (run-sql! pool "DELETE FROM links")
            (let [changes (postgres/find-history pool {:table :links :row-keys [shop] :limit 10})]
              (is (= ["delete" "update" "insert"] (mapv :row-change/op changes)))
              (is (= {:link/id shop :link/title "Order 7"} (:row-change/after (last changes)))))
            (is (= [{:n 0}] (find-rows pool "SELECT count(*)::int AS n FROM row_changes r WHERE r::text LIKE '%sesame%'"))))
          (testing "a no-edit transaction keeps only the said-once tables' rows"
            (postgres/run-in-transaction! pool {:read-only? false :log nil}
                                          (fn [tx]
                                            (postgres/mark-not-an-edit! tx :seed)
                                            (run-sql! tx (str "UPDATE prices SET price__cents = 700 WHERE price__shop_id = '" shop "'"))
                                            (run-sql! tx (str "UPDATE shops SET shop__name = 'West' WHERE shop__id = '" shop "'"))))
            (is (= 1 (count (postgres/find-history pool {:table :prices :row-keys [(str shop ",rim")] :limit 10}))))
            (is (= 3 (count (postgres/find-history pool {:table :shops :row-keys [shop] :limit 10})))))
          (testing "the history is kept as written"
            (is (thrown? Exception (run-sql! pool "UPDATE row_changes SET row_change__why = 'x'")))
            (is (thrown? Exception (run-sql! pool "DELETE FROM row_changes")))
            (is (thrown? Exception (run-sql! pool "TRUNCATE row_changes"))))
          (testing "a person's erasure deletes the history of the rows it names, and only those"
            (is (= 3 (postgres/run-in-transaction! pool {:read-only? false :log nil}
                                                   #(postgres/delete-history! % {:shops [shop]}))))
            (is (= [] (postgres/find-history pool {:table :shops :row-keys [shop] :limit 10})))
            (is (= 1 (count (postgres/find-history pool {:table :prices :row-keys [(str shop ",rim")] :limit 10}))))
            (is (thrown? Exception (run-sql! pool "DELETE FROM row_changes")) "and the purge ends with its statement"))
          (testing "the database matches what was declared"
            (is (= {:instant [] :slow [] :stops [] :changes-to-mark []}
                   (select-keys (postgres/make-plan-from-tables pool (declared [shops prices visits links]) [])
                                [:instant :slow :stops :changes-to-mark])))))))))
