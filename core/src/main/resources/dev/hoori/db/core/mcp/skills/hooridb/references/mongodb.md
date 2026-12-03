# MongoDB shell reference

Provider name in `list_connections`: `mongodb`.

HooriDB parses a **static subset of MongoDB shell syntax directly, without a JavaScript engine**. Do not write JavaScript variables (`const`, `let`, `var`), loops, functions (`function`, `=>`), arithmetic or string expressions, or arbitrary JS methods — they fail to parse before anything is sent.

## Catalog

- Hierarchy: **database -> collection / view** (no schemas).
  - `list_objects(session, connection)` lists databases.
  - `list_objects(session, connection, database)` lists collections and views; omit `schema`.
  - `describe(session, connection, database, table)` returns fields sampled from up to 100 documents and the collection's indexes; omit `schema`.

## Statements accepted

Every statement must start with `db` or `show` (one statement per call, optional trailing semicolon).

### Shell `show` commands (`query` or `execute`)

- `show dbs` / `show databases`
- `show collections` / `show tables`

### Collection read methods (`query` or `execute`)

Access collections as `db.<name>`, `db.getCollection('<name>')`, or `db['<name>']` (use `getCollection` or brackets when a name contains `-`, spaces, or clashes with a `db` method). Dotted names like `db.system.views` also work.

- `find(filter?, projection?, options?)`
- `findOne(filter?, projection?, options?)`
- `aggregate(pipeline, options?)` (read-only only when the pipeline has no `$out` or `$merge` stage)
- `countDocuments(filter?, options?)`
- `estimatedDocumentCount(options?)`
- `count(filter?)`
- `distinct(field, filter?)`
- `getIndexes()`
- `stats()`
- `explain(verbosity?).<collectionMethod>(...)`

Cursor modifiers on `find(...)` (and where applicable on `aggregate(...)`):

- `find` only: `.sort(doc)`, `.limit(n)`, `.skip(n)`, `.projection(doc)` / `.project(doc)`, `.count()` / `.size()` / `.itcount()`
- `find` and `aggregate`: `.hint(...)`, `.maxTimeMS(n)`, `.collation(doc)`, `.comment(...)`, `.allowDiskUse(bool?)`, `.explain(verbosity?)`
- Accepted no-ops: `.pretty()`, `.toArray()`, `.readPref(...)`, `.noCursorTimeout()`, `.batchSize(...)`

### Collection write methods (`execute` only)

- `insertOne(doc, options?)`
- `insertMany(docs, options?)` / `insert(docOrDocs, options?)`
- `updateOne(filter, update, options?)` — `update` must use update operators (such as `{ $set: { ... } }`) or an aggregation pipeline
- `updateMany(filter, update, options?)` — same update requirement; an empty filter `{}` triggers an all-documents warning on the approval card
- `replaceOne(filter, replacement, options?)` — `replacement` must be a document without `$` operator keys
- `deleteOne(filter, options?)`
- `deleteMany(filter, options?)` — an empty filter `{}` triggers an all-documents warning on the approval card
- `findOneAndUpdate(filter, update, options?)`, `findOneAndReplace(filter, replacement, options?)`, `findOneAndDelete(filter, options?)`
- `createIndex(keys, options?)`, `createIndexes(keysArray, options?)`
- `dropIndex(nameOrKeys)`, `dropIndexes(nameOrKeys?)`
- `drop()`

### Database methods

- Read (`query` or `execute`): `db.getCollectionNames(filter?)`, `db.getCollectionInfos(filter?)`, `db.stats()`, `db.getName()`, `db.version()`, `db.serverStatus()`, `db.hello()`, `db.aggregate(pipeline, options?)` (without `$out`/`$merge`), `db.runCommand(doc)` and `db.adminCommand(doc)` for allowed read commands
- Write (`execute` only): `db.createCollection(name, options?)`, `db.createView(name, source, pipeline, options?)`, `db.dropDatabase()`, `db.runCommand(doc)` / `db.adminCommand(doc)` for allowed write commands
- Target another database in one call: `db.getSiblingDB('other').<collection>.find(...)` (or pass the `database` tool argument; the approval card shows the effective database)

### Document syntax and BSON constructors

- Relaxed shell object/array syntax: unquoted or single/double-quoted keys, single/double-quoted strings, `//` and `/* */` comments, trailing commas, and `/pattern/flags` regex literals.
- Supported value constructors (with or without `new`):
  - `ObjectId()` / `ObjectId('<24-hex>')`
  - `ISODate('2026-01-01T00:00:00Z')` / `Date(...)` (ISO 8601 string, epoch millis, or no args for now)
  - `NumberInt(n)` / `Int32(n)`, `NumberLong(n)` / `Long(n)`, `Double(n)`, `NumberDecimal('...')` / `Decimal128('...')`
  - `UUID()` / `UUID('<32-hex-or-dashed>')`
  - `BinData(subtype, '<base64>')`, `Binary.createFromBase64('<base64>', subtype?)`, `Binary.createFromHexString('<hex>', subtype?)`
  - `Timestamp({ t: seconds, i: increment })` / `Timestamp(seconds, increment)`
  - `MinKey()`, `MaxKey()`
  - `RegExp(pattern, options?)` / `BSONRegExp(pattern, options?)`
  - `Code(js, scopeDoc?)`, `Symbol(name)` / `BSONSymbol(name)`

## What HooriDB refuses unsent

Refused in **both `query` and `execute`**:

- More than one statement per call.
- `use <database>` — pass the `database` argument on the tool call instead (or use `db.getSiblingDB(...)`).
- Raw commands that open cursors via `db.runCommand(...)` / `db.adminCommand(...)`: `find`, `aggregate`, `getMore`, `listCollections`, `listIndexes`, `listSearchIndexes`. Use `db.<collection>.find(...)` or `aggregate(...)` instead so rows are bounded.
- Any aggregation pipeline containing a `$changeStream` stage.
- Raw MongoDB 8 `bulkWrite` via `db.runCommand(...)` (it can report success while writes fail and leaves a cursor open); use one collection write method per `execute` call.
- Client session or transaction commands and fields (`startSession`, `endSessions`, `refreshSessions`, `killSessions`, `killAllSessions`, `killAllSessionsByPattern`, `commitTransaction`, `abortTransaction`, `lsid`, `txnNumber`, `startTransaction`, `autocommit`).

Additionally refused in **`query`**:

- Any write command or collection write method.
- `aggregate` containing `$out` or `$merge` anywhere (outside `$literal`).
- Any `runCommand` / `adminCommand` command not in HooriDB's read-only allowlist (or `explain` of a non-read command).
- Duplicate field names at any depth in a command document.

## Execution, results, and writes

- Results come back as **Relaxed Extended JSON** (`$oid`, `$date`, `$numberDecimal`, `$binary`, etc.), subject to the standard limits (100 rows default / 1,000 max on `query`, 100 on `execute`, 1,000 chars per cell, 256 KiB total, 60 s timeout). A field holding a nested document or array counts as one cell and is cut as Relaxed Extended JSON text when over 1,000 characters.
- Every approved `execute` **takes effect immediately and cannot be rolled back**.
- There are no transactions on MongoDB; `commit` and `rollback` withdraw any waiting request on that connection and return an error stating there is no transaction.
- A write that fails part way (for example, an ordered `insertMany` stopped by a duplicate key) returns the error together with the count of documents already changed, which stay changed.
- Passwords in `pwd` fields are masked in logs and action history.
