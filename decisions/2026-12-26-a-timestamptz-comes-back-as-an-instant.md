# A timestamptz comes back as an Instant

> From Claudia, 2026-12-26: its first handler answered a row's `:chat/created-at` and the answer was refused, "should be a moment". Iron Rainbow had met the same and turns every moment by hand, in `app.backend.wire-values` and `app.backend.handlers.run`'s `wire-safe`; groundwork-access does it too, in four of its files.

**Decision:** a `timestamptz` column, and each element of a `timestamptz[]`, is read as a `java.time.Instant`. Until v0.5.8 it was a `java.time.OffsetDateTime`, always at UTC.

**Why:**

- **It is what the column holds.** Postgres keeps a timestamptz as a moment and no offset: whatever offset it was written at is gone when the row is stored. An `OffsetDateTime` hands back an offset that was never kept. A moment is an `Instant`.
- **In and out are the same value.** An `Instant` already goes in as a timestamptz (`turn-param-value-into-jdbc-value`); the same `Instant` now comes back, so a row read and written again is `=` to itself.
- **A row fits the shape its table makes.** A column of this type is declared `:time/instant`, and `turn-table-into-row-shape` says so; the rows read from it did not fit that shape, and [groundwork-shaped-json](https://github.com/p4ulcristian/groundwork-shaped-json), whose `:time/instant` is an `Instant`, refused them on the way out. Every app paid for it with a walk over each answer.
- **An `OffsetDateTime`'s text drops the seconds at a whole minute** (`2026-09-20T16:20Z`), which the wire's grammar refuses: a trap that only bit on some rows.

**What follows for an app:** code that hinted or cast a row's moment as an `OffsetDateTime` takes the `Instant` it now gets (`.toInstant` goes away); a walk that turned rows' moments for the wire goes away. An `OffsetDateTime` given as a param still goes in as it is.

Not changed: `timestamp` is a `LocalDateTime`, `date` a `LocalDate`, `time` a `LocalTime`, `timetz` an `OffsetTime`, as JDBC reads them; a moment inside `json` or `jsonb` is the text Postgres wrote.
