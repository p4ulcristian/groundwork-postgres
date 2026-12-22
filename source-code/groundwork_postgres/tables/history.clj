(ns groundwork-postgres.tables.history
  "Every change to the rows of the tables an app keeps the history of, in
   one append-only table, row_changes: the row before and after, who, why,
   when (decisions/2026-12-21-every-table-keeps-its-history-in-one-change-log.md).

   One trigger function, public.record_change, put AFTER each row's insert,
   update and delete on every table whose map says :history :kept; another,
   public.row_changes_are_kept, refuses an update, a delete or a truncate of
   row_changes, but a delete in a transaction that purges a person's history
   (delete-history!). Every table map says :history: :kept, or why it keeps
   none (a keyword or a text); a table that says nothing stops add-history,
   so a new table is decided on the day it is made. A kept table that holds
   a credential (a link's token, a code's hash) names those columns in
   :history-leaves-out: a change of its rows is recorded without them, so
   the log never holds a copy of a secret.

   Who and why are the write transaction's own: name-the-change! sets them
   (groundwork_postgres.change_person, .change_why and one setting per extra
   column), mark-not-an-edit! marks a transaction whose rows the system
   copies or drops (a shop's seed): none of them is kept but the rows of the
   tables the history says once for (:said-once). A write that names nobody
   is \"by the system\"."
  (:require
   [clojure.string :as str]
   [groundwork-postgres.tables.names :as names]
   [groundwork-postgres.tables.quotes :as quotes]
   [groundwork-postgres.tables.types :as types]
   [malli.core :as m]
   [malli.error :as me]))

(def table-key :row-changes)

(def settings-shape
  "What an app says of its history, every key written out:
   :extra-columns, the columns of row_changes the app adds, each named by
   the write that sets it (name-the-change!'s :extra), [] for none:
   [[:row-change/api-token-id :uuid]]; :said-once, the tables whose rows a
   transaction marked as no edit still keeps (their own insert or delete
   says the copy once), #{} for none."
  [:map {:closed true}
   [:extra-columns [:sequential [:tuple [:qualified-keyword {:namespace :row-change}] :any]]]
   [:said-once [:set :keyword]]])

(defn check-settings
  "The settings, or a throw naming what is wrong."
  [settings]
  (when-not (m/validate settings-shape settings)
    (throw (ex-info (str "The history's settings don't fit: " (pr-str (me/humanize (m/explain settings-shape settings))))
                    {:type :groundwork-postgres/history-settings :settings settings})))
  settings)

(defn setting-name
  "The session setting a write names a column with:
   :row-change/api-token-id -> \"groundwork_postgres.change_api_token_id\"."
  [column-key]
  (str "groundwork_postgres.change_" (str/replace (name column-key) "-" "_")))

(def person-setting "groundwork_postgres.change_person")
(def why-setting "groundwork_postgres.change_why")
(def not-an-edit-setting "groundwork_postgres.not_an_edit")
(def purge-setting "groundwork_postgres.history_purge")

(defn table-map
  "row_changes as a table map: one row per change of a kept row, its
   primary key as text (the key's columns joined by a comma), the app's
   extra columns, and the triggers that keep it as written. Without :gates
   and :on-change, which a framework puts on its tables (groundwork's
   composer refuses a map that writes its own); an app handing the maps to
   groundwork-postgres itself adds them."
  [{:keys [extra-columns]}]
  {:table      table-key
   :history    :its-own-log
   :columns    (into [[:row-change/id :uuid {:primary-key? true :default :time-ordered-uuid}]
                      [:row-change/table :string]
                      [:row-change/row-key :string]
                      [:row-change/op [:enum "insert" "update" "delete"]]
                      [:row-change/before [:json :any] {:optional? true}]
                      [:row-change/after [:json :any] {:optional? true}]
                      [:row-change/person-id :uuid {:optional? true}]
                      [:row-change/why :string]
                      [:row-change/at :time/instant {:default :now}]]
                     (map (fn [[k type]] [k type {:optional? true}]))
                     extra-columns)
   :indexes    [{:columns [[:row-change/table :ascending :nulls-last]
                           [:row-change/row-key :ascending :nulls-last]
                           [:row-change/at :descending :nulls-first]]
                 :method :btree :ops {} :unique? false :where nil}]
   :uniques    []
   :checks     []
   :references []
   :triggers   [{:function "row_changes_are_kept" :arguments [] :timing :before :events #{:update :delete}
                 :update-of nil :for-each :row :when nil}
                {:function "row_changes_are_kept" :arguments [] :timing :before :events #{:truncate}
                 :update-of nil :for-each :statement :when nil}]})

(defn- primary-key
  "The table map's primary key columns as Postgres names them, in order."
  [{:keys [columns]}]
  (into [] (comp (filter (fn [[_ _ options]] (:primary-key? options)))
                 (map (comp names/turn-key-into-column-name first)))
        columns))

(defn- left-out-arguments
  "The columns a kept table's history leaves out, as the trigger takes
   them: after the primary key's, each with a - in front."
  [{:keys [history-leaves-out]}]
  (mapv #(str "-" (names/turn-key-into-column-name %)) (sort history-leaves-out)))

(defn- record-trigger [table-map]
  {:function "record_change" :arguments (into (primary-key table-map) (left-out-arguments table-map)) :timing :after
   :events #{:insert :update :delete} :update-of nil :for-each :row :when nil})

(defn add-history
  "The table maps with row_changes among them and the record_change trigger
   on every table whose map says :history :kept. Throws, naming them, when
   a table says no :history, keeps it without a primary key, or leaves out
   (:history-leaves-out) what is no column of it or is its primary key."
  [settings tables]
  (check-settings settings)
  (let [undecided (sort (keep (fn [t] (when (nil? (:history t)) (:table t))) tables))
        keyless   (sort (keep (fn [t] (when (and (= :kept (:history t)) (empty? (primary-key t))) (:table t))) tables))
        wrong     (sort (for [{:keys [columns history-leaves-out]} tables
                              :let [can-go (into #{} (comp (remove (fn [[_ _ options]] (:primary-key? options))) (map first)) columns)]
                              column history-leaves-out
                              :when (not (can-go column))]
                          column))]
    (when (seq undecided)
      (throw (ex-info (str "Every table says whether it keeps its history (:history :kept, or why not): "
                           (str/join ", " (map name undecided)))
                      {:type :groundwork-postgres/history-undecided :tables (vec undecided)})))
    (when (seq keyless)
      (throw (ex-info (str "A table that keeps its history needs a primary key: " (str/join ", " (map name keyless)))
                      {:type :groundwork-postgres/history-without-key :tables (vec keyless)})))
    (when (seq wrong)
      (throw (ex-info (str "A history leaves out a column of its table, not the primary key: " (str/join ", " (map str wrong)))
                      {:type :groundwork-postgres/history-leaves-out :columns (vec wrong)})))
    (conj (mapv (fn [t] (cond-> t (= :kept (:history t)) (update :triggers (fnil conj []) (record-trigger t)))) tables)
          (table-map settings))))

(defn- record-change-sql [{:keys [extra-columns said-once]}]
  (let [extra-names (map (comp names/turn-key-into-column-name first) extra-columns)
        extra-vals  (map (fn [[k type]]
                           (str "nullif(current_setting(" (quotes/quote-text (setting-name k)) ", true), '')::"
                                (types/turn-type-into-postgres-type type)))
                         extra-columns)
        said-once   (if (seq said-once)
                      (str "TG_TABLE_NAME <> ALL (ARRAY[" (str/join ", " (map (comp quotes/quote-text names/turn-table-key-into-table-name) (sort said-once))) "])")
                      "true")]
    (str "CREATE OR REPLACE FUNCTION public.record_change()
 RETURNS trigger
 LANGUAGE plpgsql
AS $function$
DECLARE
  -- groundwork-postgres's history: AFTER each row of a kept table, one row_changes row:
  -- the row before and after, who and why, as the write's transaction names them
  -- (name-the-change!); TG_ARGV, the primary key's columns, then the columns the history
  -- leaves out (a credential), each with a - in front. A transaction marked as no edit
  -- (mark-not-an-edit!) keeps none of its rows but the said-once tables'.
  left_out text[] := ARRAY(SELECT substr(a, 2) FROM unnest(TG_ARGV) AS a WHERE starts_with(a, '-'));
  old_row jsonb := CASE WHEN TG_OP <> 'INSERT' THEN to_jsonb(OLD) END;
  new_row jsonb := CASE WHEN TG_OP <> 'DELETE' THEN to_jsonb(NEW) END;
  person  text  := nullif(current_setting(" (quotes/quote-text person-setting) ", true), '');
  why     text  := nullif(current_setting(" (quotes/quote-text why-setting) ", true), '');
  copying text  := nullif(current_setting(" (quotes/quote-text not-an-edit-setting) ", true), '');
BEGIN
  IF copying IS NOT NULL AND " said-once " THEN
    RETURN NULL;
  END IF;
  IF TG_OP = 'UPDATE' AND old_row = new_row THEN
    RETURN NULL;
  END IF;
  INSERT INTO public.row_changes
    (row_change__table, row_change__row_key, row_change__op, row_change__before, row_change__after,
     row_change__person_id, row_change__why" (apply str (map #(str ", " %) extra-names)) ")
  VALUES
    (TG_TABLE_NAME,
     (SELECT string_agg(coalesce(new_row, old_row) ->> k.col, ',' ORDER BY k.n)
        FROM unnest(TG_ARGV) WITH ORDINALITY AS k(col, n) WHERE NOT starts_with(k.col, '-')),
     lower(TG_OP), old_row - left_out, new_row - left_out, person::uuid,
     coalesce(why, CASE WHEN person IS NULL THEN 'by the system' ELSE 'edited by a person' END)"
         (apply str (map #(str ",\n     " %) extra-vals)) ");
  RETURN NULL;
END $function$")))

(def ^:private row-changes-are-kept-sql
  (str "CREATE OR REPLACE FUNCTION public.row_changes_are_kept()
 RETURNS trigger
 LANGUAGE plpgsql
AS $function$
BEGIN
  -- groundwork-postgres's history is kept as written: a delete only while a person's
  -- history is purged (delete-history!, this setting on for that statement alone).
  IF TG_OP = 'DELETE' AND current_setting(" (quotes/quote-text purge-setting) ", true) = 'on' THEN
    RETURN OLD;
  END IF;
  RAISE EXCEPTION 'the history of changes is kept as written' USING ERRCODE = 'insufficient_privilege';
END $function$"))

(defn functions
  "The history's two functions, as make-plan-from-tables takes a library's."
  [settings]
  (check-settings settings)
  [{:name "public.record_change" :sql (record-change-sql settings)}
   {:name "public.row_changes_are_kept" :sql row-changes-are-kept-sql}])
