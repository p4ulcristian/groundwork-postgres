# The library's own statements are counted by kind

> From Claudia, 2026-12-26: every start of its app wrote one warning, `groundwork-metrics/label-value-not-in-set`, for the query "groundwork-postgres probe": the library warning about its own statement.

**Decision:** a statement groundwork-postgres itself makes while it runs is counted in `groundwork_postgres_query_seconds` under one of five fixed names, its kind, whatever name it carries in errors:

| kind | what is counted there |
|---|---|
| `groundwork-postgres: a planned statement` | each statement of a plan (its own name is the statement's why) |
| `groundwork-postgres: a grant` | the grants to the app's role (its own name has the role in it) |
| `groundwork-postgres: a probe's statement` | what the probe makes and reads in its rolled-back transaction |
| `groundwork-postgres: a question about a table` | whether a table has rows (its own name has the table in it) |
| `groundwork-postgres: name the change` | the settings a change's history reads |

The kinds are noted when the library loads, so they are in the `query` label's set of every pool, whenever it starts. `make-query-of-kind` (in `groundwork-postgres.queries.postgres`, not in the api) makes such a query: it keeps the name for errors and does not note it.

**Why:**

- **A pool declares the names noted before it started.** These queries are made after: the probe's at every start, so each start counted them as `"other"` and warned once. A library that warns about itself teaches people to skim warnings.
- **Their names are made from data** (a role, a table, a statement's why). Noting them would have made every one a label's value in the next pool started: a label with no bound.
- **`"other"` stays what it says:** a query an app made after its pool started, which is the app's to fix.

**Instead of:** noting the probe's one fixed name when the library loads (the grants', the plan's and the table's names would still have been counted as other, and warned when a pool with a meter ran them); or dropping the warning (it is right for an app's own late query).

Not changed: `make-query-from-sql-text` notes its name as before; a query an app makes after its pool started is still `"other"`.
