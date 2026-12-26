<p align="center">
  <img src="docs/public/logo.png" alt="HooriDB" width="96">
</p>

# HooriDB

A desktop database manager for PostgreSQL, MySQL, MariaDB, SQLite, H2, and MongoDB on Windows 11 and Linux (x64), written in Java with the GPU-rendered UI framework [rethinkj UI](https://ui.rethinkj.com).

[Website](https://db.hoori.dev) · [Docs](https://db.hoori.dev/docs) · [Download](https://github.com/hooridev/HooriDB/releases)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/public/shots/overview-dark.webp">
  <img alt="HooriDB with the Workspace tree on the left and the orders table open in a tab" src="docs/public/shots/overview-light.webp">
</picture>

## Status

Early development. Only nightly builds are published so far, as pre-releases on [GitHub Releases](https://github.com/hooridev/HooriDB/releases). See [Limitations](https://db.hoori.dev/docs/reference/limitations) for what is not supported yet.

## Features

- **Workspace**: Organize connections in nested folders, mark tree rows and tabs with one of ten colors, store passwords in the system keyring, and move items without disconnecting open connections.
- **Schema browser**: Connect to multiple servers at once and expand databases, schemas (PostgreSQL and H2), tables, views, and columns on demand.
- **Edit table**: Add, rename, change, or drop columns on writable SQL connections. Create indexes, unique keys, and foreign keys. Preview and copy the generated DDL before deciding whether to execute it.
- **Table data**: Read table and view rows in pages as you scroll or use paging buttons, with columns sized to their content when a table, view, collection, or console result opens, and inspect cells in a side value panel that formats and colors JSON, marks syntax errors, and loads shortened table values whole by primary key when the table has one.
- **SQL console**: Run the statement at the caret, a selection, or all statements on a dedicated connection with keyword and object completions, inline error underlines, pinned result tabs, and a Messages log; open consoles are restored unconnected on the next start.
- **Functions and procedures**: Browse the routines of PostgreSQL, MySQL, and MariaDB schemas with their arguments, read their source, edit, create, and drop them after a preview of the statements, and run them with a value or NULL for each argument in a console that binds the values.
- **SQLite**: Open or create a local database file, browse tables and views in `main`, edit rows, and run SQL with SQLite highlighting, parameter prompts, trigger support and `EXPLAIN QUERY PLAN`.
- **H2** supports local `.mv.db` files, named in-memory databases and TCP or TLS servers. Browse schemas, edit tables and rows, and run SQL with H2 highlighting, completions, parameter prompts, `EXPLAIN` and `EXPLAIN ANALYZE`.
- **MongoDB**: Browse databases, collections, and sampled document fields, view documents as a grid, Relaxed Extended JSON, or a tree, edit, insert, copy, and delete one document at a time, and run shell statements (`find`, `aggregate`, write methods, indexes, `runCommand`, and more) in a console with completions; connections can be set to read-only so HooriDB sends only read commands.
- **Transactions**: Switch each SQL console between Auto and Manual commit, commit or roll back open transactions, and get prompted before closing tabs, switching databases, disconnecting, exiting, or running an `UPDATE` or `DELETE` without `WHERE` (or `LIMIT` on MySQL and MariaDB).
- **TypeScript types**: Generate TypeScript interfaces or types from the tables and views of a PostgreSQL or H2 schema, a MySQL or MariaDB database, or one table, with enums as unions of their values and comments as JSDoc, or of MongoDB collections from a sample of their documents read in batches, then copy them or save them as a `.ts` file; configure how `bigint`, decimals, dates, and NULL are written in **Settings > TypeScript types**.
- **ER diagrams**: Open an interactive ER diagram of any PostgreSQL, MySQL, MariaDB, or H2 table and its foreign-key neighborhood (depth 1–3, up to 50 tables across schemas or databases, with columns, foreign keys, and indexes), double-click a card to open its rows, and save diagrams to the Workspace with their depth, pinned positions, and table modes kept across restarts.
- **Check NOT NULL**: Find the nullable columns of PostgreSQL, MySQL, and MariaDB tables that hold no NULL, from foreign keys, statistics, indexes, and a probe of the first rows before at most one scan per table, with large tables left unchecked by default, a time limit per statement, progress, and cancel.
- **Copy tables**: Copy the tables you check from one PostgreSQL, MySQL, or MariaDB database or schema into another connection, database, or schema of the same server type, under their own names or others, creating the tables the target lacks (or all of them anew) with their keys and indexes, in batches, with progress, cancel, skipping rows the target refuses where asked, and a list of what failed.
- **Statement history**: Keep up to 1,000 recent statements per connection, search them, insert them back into a console, or clear them.
- **Workspace queries**: Keep reusable SQL and MongoDB shell queries in Workspace folders beside your connections, autosave edits as you type, and choose the target connection at the caret when you run one.
- **Command palette**: Run menu commands from the keyboard (`Ctrl+Shift+P` or `F1`) and jump to tables and views by name (`Ctrl+P`, or `@` in the palette), loading unread databases on demand.
- **Tabs and windows**: Reorder tabs, drag them out or move them into separate windows, and choose from six color presets in light or dark mode with three window decorations.
- **Driver management**: Download PostgreSQL, MySQL, MariaDB, Xerial SQLite, and H2 JDBC drivers and the MongoDB Java driver from Maven Central after confirmation, verify checksums, and list or delete downloaded versions in **Settings > Drivers**.
- **Built-in updates**: Check GitHub Releases on startup when running from an installed app image, switch between Stable and Nightly channels in **Help**, and roll back automatically if a new version fails to show its first frame.

| | |
| --- | --- |
| <picture><source media="(prefers-color-scheme: dark)" srcset="docs/public/shots/value-panel-dark.webp"><img alt="The products table with the value panel showing formatted jsonb data" src="docs/public/shots/value-panel-light.webp"></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/public/shots/completion-dark.webp"><img alt="SQL console editor showing column name completions and data types" src="docs/public/shots/completion-light.webp"></picture> |
| <picture><source media="(prefers-color-scheme: dark)" srcset="docs/public/shots/transaction-dark.webp"><img alt="SQL console in Manual commit mode with an open transaction and Commit and Rollback buttons" src="docs/public/shots/transaction-light.webp"></picture> | <picture><source media="(prefers-color-scheme: dark)" srcset="docs/public/shots/palette-dark.webp"><img alt="Command palette listing menu commands and keyboard shortcuts" src="docs/public/shots/palette-light.webp"></picture> |

## Install

Each release on [GitHub Releases](https://github.com/hooridev/HooriDB/releases) bundles its own runtime (no separate Java installation needed) and includes a `SHA256SUMS` file.

**Windows**: Requires Windows 11 or later (x64) with a Direct3D 12 graphics adapter. Run `HooriDB-<version>-windows-x64-setup.exe` to install for your user account into `%LOCALAPPDATA%\Programs\HooriDB` without administrator rights, or extract `HooriDB-<version>-windows-x64.zip` into a writable folder and run `HooriDB.exe`.

**Linux**: Requires Linux (x64) with glibc 2.38 or later and a Vulkan graphics adapter. Extract `HooriDB-<version>-linux-x64.tar.gz` into a writable folder (such as `~/.local/opt`) and run `~/.local/opt/HooriDB/bin/HooriDB`; starting from the unpacked bundle writes a desktop entry to `$XDG_DATA_HOME/applications/dev.hoori.db.desktop`.

See [Install](https://db.hoori.dev/docs/get-started) for full instructions and requirements.

## Build from source

Requires JDK 25 and Maven 3.9 or later (there is no Maven Wrapper). The first build downloads rethinkj UI and its platform native JARs from Maven Central Snapshots and requires network access; nothing native is compiled locally.

```sh
mvn verify                                # build and test everything
mvn -q -pl app -am compile exec:exec      # start the app in a window
mvn spotless:apply                        # format the Java code
mvn -Pbundle verify                       # build the release bundle for this platform
```

| Directory | Artifact | Purpose |
| --- | --- | --- |
| `core/` | `hooridb-core` | Connections, metadata, and queries (no UI dependencies). |
| `app/` | `hooridb-app` | Desktop app: state, views, and windows (`dev.hoori.db.app.HooriDb`). |

The website and documentation live in `docs/` (requires [Bun](https://bun.com) 1.4.5 and Node.js 24 or later):

```sh
cd docs && bun install && bun run dev
```

`bun install` also puts the Bun that the website's scripts run into `docs/node_modules`: the canary `1.4.5-canary.20261120.1`, pinned in `package.json` and `bun.lock`, as the first Bun with a linter. In `docs/`, `bun run lint` (rules in `.oxlintrc.json`), `bun run fmt` (settings in `bunfig.toml`) and `bun run check` (types) run it by its path, as the website's workflow does; a plain `bun fmt` or `bun check` runs the Bun on the `PATH` instead.

### Focused tests

From the repository root, format edited Java files and run a test in one Maven process. Replace the example class with the one you need.

```sh
mvn -pl core -Dtest=ConnectionProfileTest -DratchetFrom=HEAD spotless:apply test
mvn -Papp-tests -Dtest=PlanViewTest -DratchetFrom=HEAD spotless:apply test
```

The `app-tests` profile builds core's test fixtures and runs tests only in app. Both commands fail if the selected module has no matching test. The Git filter limits formatting to files changed since `HEAD`, including new files. It helps most on a fresh checkout. Omit `-DratchetFrom=HEAD` to use the normal Spotless cache, or omit both that option and `spotless:apply` to rerun tests without formatting.

When several agents edit one checkout, run Maven commands sequentially to avoid overwriting build outputs and share a final `mvn verify`. For concurrent builds in separate checkouts, `-Dtest.forks=1` limits each module to one test JVM and one set of database servers.

## Contributing

Bug reports and pull requests are welcome on [GitHub](https://github.com/hooridev/HooriDB). Use [Conventional Commits](https://www.conventionalcommits.org/) for commit messages and run `mvn spotless:apply` before committing (`mvn verify` checks formatting). `mvn verify` also runs `SourceRulesTest`, which checks the code's rules, and CI runs `.github/repo-policy.sh`, which checks what a pull request may add.

## License

MIT License. Copyright (c) 2026 Patrick Trautmann and the HooriDB contributors. See [LICENSE](LICENSE).
