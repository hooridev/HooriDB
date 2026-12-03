# PostgreSQL reference

Provider name in `list_connections`: `postgresql`.

## Catalog and identifiers

- Hierarchy: **database -> schema -> table / view**.
  - `list_objects(session, connection)` lists databases.
  - `list_objects(session, connection, database)` lists schemas.
  - `list_objects(session, connection, database, schema)` lists tables and views with their kind.
  - `describe(session, connection, database, schema, table)` requires `database`, `schema`, and `table`.
- Quote case-sensitive or reserved identifiers with double quotes: `"mySchema"."MyTable"`.
- PostgreSQL connections are per database:
  - Pass `database` on `query` to target a specific database (defaults to the connection's database).
  - On `execute`, the first statement pins the open transaction to its `database`; call `commit` or `rollback` before executing against another database.

## `query` rules

- Accepts **one plain-read statement** only: `SELECT`, `SHOW`, `VALUES`, `TABLE`, or a `WITH` whose CTEs and main query are plain reads.
- Refused unsent:
  - Multiple statements (any semicolon before the end).
  - `SELECT … INTO` (creates a table).
  - `:=` outside quotes/comments — use `=>` for named function arguments instead of `:=` (for example `fn(arg => 1)`).
  - `USE`, `SET`, `EXPLAIN`, transaction control, and any write or DDL statement (including data-modifying CTEs such as `WITH … AS (INSERT …)`).
- Runs on a dedicated read-only session inside a transaction that is rolled back when the query finishes. It never sees uncommitted writes from `execute`.
- Note: a function called inside `SELECT` can still have side effects if PostgreSQL permits it, even in a read-only transaction; HooriDB reminds the user on the approval card.

## `execute` and transactions

- Runs inside an explicit manual transaction that HooriDB opens and holds until `commit` or `rollback`.
- Refused unsent:
  - Multiple statements per call.
  - SQL `USE`.
  - Transaction control: `BEGIN`, `START TRANSACTION`, `COMMIT`, `END`, `ABORT`, `ROLLBACK` (except `ROLLBACK TO [SAVEPOINT] <name>`, which keeps the transaction open), and `PREPARE TRANSACTION`.
- **Transactional DDL:** PostgreSQL does not implicitly commit on DDL; most `CREATE`, `ALTER`, `DROP` and `TRUNCATE` statements stay inside the open transaction until `commit` or `rollback`. Some cannot run inside a transaction at all and fail there, as `CREATE DATABASE`, `DROP DATABASE`, `CREATE INDEX CONCURRENTLY`, `DROP INDEX CONCURRENTLY`, `REINDEX … CONCURRENTLY` and `VACUUM`; the failure aborts the transaction (see below).
- **Failed transactions:** if any statement in an open transaction fails, PostgreSQL marks the transaction as aborted (`Open (failed)`). Subsequent statements fail until you call `rollback` (or roll back to a `SAVEPOINT` created earlier in the same transaction).
- **Inspecting uncommitted work:** run `SELECT` through `execute` (not `query`) to read uncommitted changes in the same transaction.
- **Returning rows:** `INSERT`/`UPDATE`/`DELETE … RETURNING …` returns bounded rows (up to 100 rows, 1,000 chars per cell, 256 KiB total).
- `UPDATE` or `DELETE` without a `WHERE` clause is flagged with a warning on the user's approval card.
- Server notices/warnings from `execute` are returned in `warnings`.
