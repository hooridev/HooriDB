---
name: hooridb
description: Work with PostgreSQL, MariaDB, MySQL, and MongoDB databases through HooriDB's MCP tools, approvals, transactions, and limits.
---

# Using HooriDB over MCP

HooriDB exposes database connections that the user explicitly opted into (**Read only** or **Read and write**). The user sees every connection use, query, write, and SQL commit in HooriDB's **Agents** tab. Approval depends on the operation, the user's grants and the connection settings (section 3).

## 1. Session lifecycle

1. Call `open_session` (optional `client` display label, shown to the user as unverified) to get an opaque `session` handle. Pass it to every session-scoped tool.
2. Call `list_connections` (no session or approval needed) to see exposed connections: `id`, `name`, `provider` (`postgresql`, `mariadb`, `mysql`, `mongodb`), `access` (`read_only` or `read_write`), and `connected`. Host, port, user, and password are never returned.
3. Call `end_session` when finished.
   - Ending a session rolls back any open SQL transaction (never commits), closes its read and write lanes, and withdraws any waiting request.
   - If a `commit` is already running, wait for it via `await_approval` before calling `end_session`; otherwise it finishes in the background and its outcome is reported only to the HooriDB user.
   - At most **4 agent sessions** may be open at once.
   - Sessions expire after **10 minutes** with no call, no waiting request, and no open or possibly open SQL transaction.

## 2. Browsing the catalog

- `list_objects(session, connection, database?, schema?)` lists one level at a time:
  - Omit `database` to list databases.
  - Pass `database` to list schemas (PostgreSQL), tables and views (MariaDB/MySQL), or collections and views (MongoDB).
  - Pass `database` and `schema` (PostgreSQL only) to list tables and views with their kind.
- `describe(session, connection, database, schema?, table)` returns:
  - **SQL:** columns (type, nullable, primary key position), foreign keys, and indexes.
  - **MongoDB:** sampled fields from up to 100 documents and indexes.
- The first catalog request asks the user to approve the connection unless they already approved its use in this session. Automatic approval of a plain SELECT does not grant catalog access. Once approved, catalog calls (`list_objects`, `describe`) run on the tree's read-only connection without asking again for the rest of the session.

## 3. Approvals and `await_approval`

- **Use connection:** a catalog request can ask the user to connect and approve catalog access. Approving a statement can also connect the database and run the statement shown on its card.
- **`query`:** asks on each call unless the user grants reads for the session or the SQL profile automatically approves a plain SELECT. MongoDB has no SELECT auto-approval.
- **`execute`:** always asks on every call.
- **`commit`:** always asks, listing every statement in the open SQL transaction; if another statement is added meanwhile, HooriDB updates the card and asks again.
- **`rollback`:** needs no approval.
- At most **one request per session** may wait or run at a time (except `commit` and `rollback`, which first withdraw any waiting request on that connection).
- Calls answer within **~50 seconds**. If the outcome is not there yet, the tool returns `pending (request n)`: the user may not have answered, or an approved write, or a read a grant covered, may still be running.
  - Call `await_approval(session, request)` with that positive integer `n` to wait another ~50 seconds for the outcome; repeat it on the same request until it finishes. Do not send the statement again.
  - Calling `await_approval` again for any of the session's **last 50 requests** returns the same outcome without running it again.
  - Waiting requests expire after **10 minutes** without approval.
- Lowering access, disconnecting, changing the target or deleting a connection withdraws waiting requests and revokes session grants.

## 4. `query` vs `execute`

| Aspect | `query` | `execute` |
| --- | --- | --- |
| Required access | `read_only` or `read_write` | `read_write` only |
| Approval | Each call unless a read grant or plain SELECT auto-approval applies | Every call |
| SQL session | Dedicated read-only session in a transaction rolled back at the end | Dedicated writable session with auto-commit off (manual transaction) |
| Sees uncommitted SQL writes | **No** (separate session) | **Yes** (run `SELECT` through `execute` to inspect uncommitted changes) |
| MongoDB session | Dedicated read-only `DocumentSession` | Dedicated writable `DocumentSession`; takes effect immediately |
| Row limit | `max_rows` (default 100, max 1,000) | Up to 100 rows (for `SELECT` / `RETURNING` / document results) |

### SQL transactions (`execute`, `commit`, `rollback`)

- HooriDB owns the transaction (never auto-commit). Do not send `BEGIN`, `COMMIT`, `ROLLBACK`, `SET autocommit`, or SQL `USE`; HooriDB refuses them unsent.
- The open transaction is pinned to the `database` of its first `execute`. Subsequent `execute` calls in the same transaction must omit `database` or pass the same database.
- Run `SELECT` through `execute` (not `query`) when you need to verify uncommitted writes before calling `commit`.
- Call `commit(session, connection)` to ask the user to commit the transaction, or `rollback(session, connection)` to discard it immediately without asking (`rollback` waits for any running `execute` to settle and is refused while `commit` runs).
- Never assume an uncertain commit failed; HooriDB reports an uncertain outcome once without repeating it.

### MongoDB writes (`execute`)

- MongoDB has no shell sessions or transactions in HooriDB.
- Every approved `execute` takes effect immediately and cannot be rolled back.
- Calling `commit` or `rollback` on MongoDB withdraws any waiting request on that connection and answers that there is no transaction.

## 5. Limits and value encoding

- **Rows:** 100 by default on `query` (up to **1,000** via `max_rows`); up to 100 rows on `execute`. Truncated cursors are closed and marked (`truncated: true`, `truncatedReason`).
- **Cells:** cut at **1,000 characters** with `… [truncated]` (`cellsTruncated: true`). On MongoDB, a field holding a nested document or array counts as one cell and is cut as Relaxed Extended JSON text when longer.
- **Response size:** at most **256 KiB** per response, enforced while building the result (`truncatedReason: "response_size"`).
- **Statement timeout:** **60 seconds** per statement, after which HooriDB tries to cancel it. A server may still have applied it: an SQL write that went through stays in the uncommitted transaction, which `rollback` discards, and a MongoDB write stopped at its deadline is reported as of unknown effect. Inspect the database before you retry an uncertain write.
- **Answer bound:** **~50 seconds** per tool call before returning `pending (request n)`.
- **SQL JSON values:** exact numbers outside IEEE 754 double precision (`±(2^53 - 1)`) are returned as strings; dates, times, and moments as ISO 8601; binary values as lowercase hex (cut at 1,000 hex characters).
- **MongoDB JSON values:** returned as Relaxed Extended JSON (`$oid`, `$date`, `$numberDecimal`, `$binary`, and related wrappers). A long `$binary` value is cut without an inline marker and still looks valid; only `cellsTruncated: true` tells.
- **Before reusing a returned value** in a statement, check `cellsTruncated`: a cut value is not the stored one.

## 6. Dialect references

Read the matching reference before writing non-trivial statements for a provider:

- [PostgreSQL reference](references/postgresql.md)
- [MariaDB and MySQL reference](references/mariadb-mysql.md)
- [MongoDB shell reference](references/mongodb.md)
