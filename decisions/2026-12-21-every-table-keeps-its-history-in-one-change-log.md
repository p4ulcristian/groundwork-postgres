# Every table keeps its history in one change log

> From Iron Rainbow, 2026-12-21 (ironrainbow#2825, #1451): an order's history was about to become its own table. Iron Rainbow already kept every hand edit of 70 tables in one append-only `row_changes` through one trigger; the orders were left out, and the next "what changed?" would have been another table again.

**Decision:** the change log is groundwork-postgres's, for every app's tables:

- **One append-only table**, `row_changes`: the table, the row's primary key as text, insert/update/delete, the row before and after as JSON, the person, the why, when; plus the app's own columns (`:extra-columns`, Iron Rainbow's API token). An update that changes nothing is not a change.
- **One trigger function**, `public.record_change`, AFTER each row's insert, update and delete of every table whose map says `:history :kept`, handed its primary key's columns. `public.row_changes_are_kept` refuses an update, a delete and a truncate of `row_changes`.
- **Every table map decides**: `:history :kept`, or why it keeps none (its own log, a secret). `add-history` stops on a map that says nothing, so a new table is decided the day it is made.
- **A kept table's credentials stay out of the log**: `:history-leaves-out [:order/view-token]` names the columns recorded in no before or after (a guest's order link, a code's hash). The change is still told. A log everything is copied to is the one place a secret must not reach, and leaving the whole table out would lose the order's history for one column.
- **The write names itself**: `name-the-change!` sets who and why for the transaction (a framework's write step does it once for every write); a write that names nobody is "by the system". `mark-not-an-edit!` marks a transaction whose rows the system copies or drops (a shop's seed): none kept, but the said-once tables' rows, which tell the copy once.
- **A person's erasure** may delete the history of the rows it names (`delete-history!`), the only delete allowed, for that statement alone.

**Why:** one log answers every "what changed, who, why" for every table, now and later, instead of a history table per question. It is the database's: no write path can forget it.

**Instead of:**
- **a history table per table** (an order history, a price history…): every column written twice, the same answer as the one trigger, and one more each time
- **each app its own trigger**: Iron Rainbow's worked; the next app would copy it with its own names
