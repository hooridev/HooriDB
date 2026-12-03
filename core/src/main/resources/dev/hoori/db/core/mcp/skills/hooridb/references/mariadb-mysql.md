# MariaDB and MySQL reference

Provider names in `list_connections`: `mariadb` and `mysql`.

## Catalog and identifiers

- Hierarchy: **database -> table / view** (no schemas).
  - `list_objects(session, connection)` lists databases.
  - `list_objects(session, connection, database)` lists tables and views; omit `schema`.
  - `describe(session, connection, database, table)` requires `database` and `table`; omit `schema`.
- Quote reserved or special identifiers with backticks: `` `my_db`.`my_table` ``.
- Local file loading (`LOAD DATA LOCAL`) is disabled at the driver on agent sessions.

## `query` rules

- Accepts **one plain-read statement** only: `SELECT`, `SHOW`, `VALUES`, `TABLE`, or a `WITH` whose CTEs and main query are plain reads.
- Refused unsent:
  - Multiple statements (any semicolon before the end).
  - `SELECT … INTO` (writes variables or files).
  - `:=` user-variable assignments (a user variable outlives rollback).
  - `USE`, `SET`, `EXPLAIN`, `DESCRIBE` / `DESC`, transaction control, and any write or DDL statement.
- Runs on a dedicated read-only session inside a transaction that is rolled back when the query finishes. It never sees uncommitted writes from `execute`.

## `execute` and transactions

- Runs inside a manual transaction (`autocommit = 0`) pinned to the `database` of its first `execute`.
- Refused unsent:
  - Multiple statements per call.
  - SQL `USE` (pass the `database` argument on the first `execute` of the transaction instead; also refused inside MariaDB's `SET STATEMENT … FOR USE …`).
  - Transaction control: `BEGIN`, `START TRANSACTION`, `COMMIT`, `ROLLBACK` (except `ROLLBACK TO [SAVEPOINT]`), `SET autocommit = …` (including `@@autocommit` or quoted forms), and `XA` statements.
  - `LOCK TABLES` and `UNLOCK TABLES`.
  - Statements that may end a transaction unseen: `CALL`, `EXECUTE` (including MariaDB's `EXECUTE IMMEDIATE`), and compound blocks containing them.
  - **Implicit-commit statements while the transaction already holds uncommitted statements.**

### Implicit-commit statements

These are HooriDB's preflight rules, which count a statement as committing implicitly where MariaDB or MySQL may commit the active transaction before running it. They err on the side of caution; the server decides what it actually commits:

- DDL on non-temporary objects: `CREATE`, `ALTER`, `DROP`, `RENAME`, `TRUNCATE` (HooriDB does not count `CREATE` / `DROP` of a `TEMPORARY TABLE`, including MariaDB's `CREATE OR REPLACE TEMPORARY TABLE`; other DDL on a temporary table, such as `ALTER TABLE` or `CREATE INDEX`, can still commit on MySQL).
- Account and privilege management: `GRANT`, `REVOKE`, `SET PASSWORD`, `SET DEFAULT ROLE`.
- Table maintenance and loading: `ANALYZE TABLE`, `OPTIMIZE TABLE`, `REPAIR TABLE`, `CHECK TABLE`, `IMPORT TABLE`, `CACHE INDEX`, `LOAD INDEX`, `LOAD DATA`, `LOAD XML` (note: MariaDB's `ANALYZE SELECT` does not implicitly commit).
- Administrative and replication statements: `FLUSH`, `RESET` (except `RESET PERSIST`), `PURGE BINARY LOGS` / `PURGE MASTER LOGS`, `INSTALL`, `UNINSTALL`, `SHUTDOWN`, `RESTART`, `CLONE`, `CHANGE MASTER` / `CHANGE REPLICATION`, `START` / `STOP` replication targets.
- Compound blocks or `SET STATEMENT … FOR` wrapping any of the above.

Rules in HooriDB:

- While the transaction already has uncommitted statements, any implicit-commit statement is **refused unsent**. Call `commit` or `rollback` first.
- When the transaction is empty, an implicit-commit statement is allowed alone; the approval card warns that it commits immediately upon approval without a separate `commit` call.
- Whether a transaction is still open after such a statement (MySQL's `LOAD DATA` into InnoDB, for one, can leave its rows uncommitted) is what the returned `transaction` state says: check it, and `commit` or `rollback` before ending the session.

### Non-transactional storage engines and warnings

- Writes to tables using a non-transactional storage engine (such as MyISAM) take effect immediately on `execute` and cannot be rolled back. HooriDB warns about this on every MariaDB/MySQL `execute` card.
- Server warnings returned by `execute` are included in `warnings`; an incomplete rollback (server warning `1196`) is also reported.
- `UPDATE` or `DELETE` without a `WHERE` clause is flagged with a warning on the approval card.
- Run `SELECT` through `execute` (not `query`) to inspect uncommitted writes in the same transaction.
