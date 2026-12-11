# HooriDB

A database manager for the desktop: connect to databases, browse their schemas, run queries, look at
and edit data. It is written in Java and draws its windows with
[rethinkj UI](https://ui.rethinkj.com), a native, GPU-rendered UI framework, whose first app it is.

Status: early. The app opens a frameless window with its menus behind a button in its title bar (or
F10), the workspace beside empty tabs, and a status line that counts the open connections and the
consoles that may hold uncommitted work, and shows the version, which opens About; connections can
be created, edited, duplicated and deleted, with their passwords in the system keyring and the rest
in the workspace (`workspace.json`), a tree
of folders and connections, which the first start fills from an earlier version's `connections.json`
where it is missing, and tested from their dialog, which downloads the JDBC driver from Maven
Central after asking: the recommended version, or one the connection chose from the repository's
list; a connection of MariaDB that reaches a server of MySQL, or the reverse, as their drivers can,
is refused as it opens where the server surely is the other one (MariaDB by its version, MySQL by
its `@@version_comment`), naming the server, as their SQL differs. The sidebar, Workspace, which the rail closes and opens again, as its divider does by a double
press or a drag at the width it had, shows folders, nested to any
depth up to 240, beside the connections and queries: its "+", the File menu and a folder's menu make a folder, named in a dialog, a connection,
or a query (SQL or MongoDB shell, not bound to a connection), which go into the folder selected or
that of the entry selected, and a duplicate goes right after its original; a folder or query is
renamed in a dialog, folders, connections and queries move by Move to, which lists the top and every
folder by its path, or by dragging them before, after or into a folder, in any order, and a move
leaves a connection connected with its tabs; whether a folder is open is saved, and Delete… of one
that holds something asks first, with the number of its connections and queries, and moves what it
holds up a level or deletes it, each connection as its own Delete… does after the questions of all
their consoles and open query tabs, and then the folder; one whose password the keyring did not
delete stays, with its folder, and the dialog names it. Opening a query opens a console tab bound
to it (one tab per query, titled by its name, colored by its current target, autosaving text edits
into `workspace.json`, colored, split and completed by standard SQL until it has a target);
running it asks for the target connection in a menu at the caret
(connections of its language, the last target first, then connected ones, with color mark, folder
path and read-only note), silently re-running only when exactly one connection of that language is connected and is
the last target, and switching targets asks via the console's existing question before ending the
old session, clearing every result (pinned too) and resetting the database to the new target's
default. Settings, Drivers (also reachable via the palette as `Settings: Drivers`) lists the versions downloaded of each kind with
their sizes, downloads one and deletes one that no open connection uses. While a driver or an
update downloads, the main window's taskbar button shows how far, on Windows, an update's as running
as its size is not known; a console's statement that ran 10 s or longer and a Commit that did not
commit ask for the attention of their window where it is not active, as an agent's request does. Opening a connection in the
tree connects and reads its databases, schemas, tables and views, and columns with their foreign
keys and indexes (marking key columns, listing outgoing and incoming keys under a table's Foreign
keys node, where Enter or a double press opens the related table, and listing indexes with their
columns under its Indexes node), one level at a time
as they are opened; several connections are open at once. A double press or Enter on a table or view
opens its rows in a tab, read late in pages on its connection's lane, with the rows in view in its
status line, buttons that scroll a page back or on, or to the first or last row, and, on SQL
servers, WHERE and ORDER BY fields with completion that narrow and order the rows and count,
a Conditions… button beside WHERE that opens the kit's condition builder over the table's columns
(with OR, nested groups and Not equal, translated by the dialect, joined to hand-written text and
to the header filters, which it shows beside its own clause where it can express them),
sortable and filterable column headers (other than JSON and OTHER, and binary data for filters;
Shift+press adds a sort column, and header filters with chips above the grid join their conditions
into WHERE with AND while keeping hand-written text) that write their clauses into WHERE or ORDER
BY and apply them after asking about pending edits, a filter that keeps no row saying so under
the header, whose filters stay usable, with a button that clears WHERE and them,
grid context menu items to follow outgoing and incoming foreign keys from a row (opening or reusing
the related table's tab filtered to its key values, keeping ORDER BY and asking about pending edits),
and Open in console to add its SELECT and applied clauses to the end of a console open on its
database, or to a new console where none is or Settings asks for a new one; tabs move, split into
groups side by side or stacked (Control+\, a tab's menu, or a drop on a group's edge; F6 goes from
group to group), and tear off into windows of their own; a tab bar's "+" and Control+T open a
console on the connection of the tab in front, a tab's menu reveals it in Workspace, and a tab's
tooltip names its connection and the database, schema and object it shows; a table's and a
console's toolbar move the actions that do not fit into a More menu, keeping a console's Run and a
table's path, Columns and view switcher in place. The columns of a table and of a console's result
fit their first rows once, and a table's fit again where a refresh finds other columns; they are
hidden, moved and frozen at the left from their headers' menu, by dragging a header or in the
chooser of Columns, which a table's toolbar opens too, and keep that layout while their columns
keep their names. A moment, a timestamp
with a time zone, shows and is copied in the computer's time zone, or the one Settings picks, with
the offset it has there, or, where Settings asks for database time, as the server gave it, with the
offset the server wrote (a table's on PostgreSQL in UTC, as core asks for it); its tooltip shows the
other form, and one the server gave no text of, as an edited one, shows in the zone.
Control+F in the grid of a table, a collection, a console's result or the statement log opens the
kit's find bar, which finds a value in the rows read, without filtering them or reading more to
search, and selects each match in turn, scrolling to it as a user would. Two or more numbers of
numeric columns selected in the grid of a table, a collection or a console's result, of the rows
read and up to 10,000 cells, show their count, sum, average, minimum and maximum in its status line,
summed again only where the selection or those rows change. Shift+Enter in a grid, or the button
in its status line, opens a panel beside it with the value of the current cell, which follows the
selection: JSON (PostgreSQL's `json` and `jsonb`, MySQL's and MariaDB's `json`) formatted and
colored, and with its first problem marked and shown after its line where it is not valid; a table reads a value cut short
whole by its row's primary key, a console's result keeps long values whole up to a budget and
their start beyond it, and a MongoDB console's shows the value in its document. A connection can
carry a color, which marks its row and its tabs and softly washes a window from its top left
corner while one of its tabs is in front (green while none with a color is); the main window's
title bar names the active tab's connection, with the tree's menu of it, and a console's database
and, where the server has transactions, its Auto or Manual, Commit and Rollback, while the console
is in front, and its middle opens the command palette. "New console", in a connection's menu or
the File menu, opens a tab with an SQL editor that runs the statement at the caret, which it
outlines, the selection or all of them on a connection of its own, with each result's rows read in portions as they scroll, its
open cursor shown with the planner's estimate and Stop reading and given up by itself after 30 s
idle or at 100,000 rows, a
count for a change, and a log of what ran in Messages, a gutter marker on each statement's first
line (before it ran, to run it; after, its last outcome with time and rows or count to run it again,
moving with edits), an error at the place the server names in its own markup layer so it moves with
edits and shows its message after its line with the caret there, live client-side checks with quick
fixes (replacing misspelled qualified columns and adding a missing `WHERE`), inline inlay hints
for `INSERT … VALUES` column names and multi-argument function or routine parameters, quick
documentation on hover or
Control+Q for a table's kind, schema, columns, foreign keys and indexes, a column's type, table and
foreign key references, or a cached stored routine (looked up off the app's thread, which waits
for what the tree lacks, read on the tree's connection, which an editor on another database of
PostgreSQL opens ahead, and kept there, and given up as its tab closes or its console goes to
another database or connection), Control+B and Control+click on a table, column or routine name to
open its table or routine in a tab (or the referenced table where the column is in one outgoing
foreign key), Control+Alt+L to lay its SQL out, changing only white space, and completions of
keywords, functions, stored routines (including procedures after `CALL`), dialect cast data types
after `::` or `CAST(… AS …)`, `SELECT` aliases in `ORDER BY`/`GROUP BY` (and `HAVING` on
MySQL/MariaDB), foreign-key joins and ON conditions, and the schemas, tables and columns the tree
read or reads for it (with `PK`/FK/`not null` badges, caret placement inside `()`, live-refreshed
documentation beside the list, and the same SQL assist shared with view and routine tabs), the list
waiting on its loading row while it reads, and a column's table or a table's schema after a name
that two of them share, such a column of the statement's put in after its alias or table where
SQL takes one there; it switches
databases and cancels what runs. It commits each statement by itself in Auto, and in Manual Commit
and Rollback end the transaction, whose state it
shows as the server says it, and as possibly open where the server has not said; closing it,
switching auto-commit or the database, disconnecting, changing or deleting its connection and
closing HooriDB ask first while one may be open. In Manual, and while a transaction is open, it
reads each result whole before showing it and keeps the first 100,000 rows of each, asking first
where the server's plan estimates more; it asks before an UPDATE or DELETE without a WHERE in any
mode; while a change of its connection is saved or deleted it runs nothing. The tree's and the
counts' sessions of a connection to a server of SQL are always read-only at the server from their
opening, on any database, so that browsing refuses what writes, and a clause that would turn that
off is not sent; such a connection may also be read-only as a whole, which makes its consoles' and
planner's sessions read-only too and its tables not editable. What finishing a session's work
reports, a read's commit as it is given up, Commit's or Rollback's failure or warnings, a closing session's
failure, and any outcome of a call on its session that the console no longer takes, as when it was
cancelled or closed, goes to a list of notices in the Notices panel, which the rail at the main
window's left edge opens in place of Workspace and which counts them on its button, until
dismissed, and stops what
waited on it; a Commit or Rollback that fails or does not answer can be left by ending the
connection; closing a session ends within a bound, and Exit, also without the workspace's file,
waits for the sessions it ends and stays open on a failure. The system keyring's calls run one after
another; one that does not answer can be given up, and what is asked of the keyring next waits
behind it; a saved password it does not give in time is asked of the user, and where the dialog does
not know what the keyring holds, not keeping the password there deletes it. A command palette
(Control+Shift+P, or the View menu) runs the menus' commands in its window, and finds the tables and
views the tree has read and workspace queries by name and opens one, after the commands on
non-blank text or alone after `@` (Control+P), where it also offers databases not read yet and reads
one when chosen, and after them, on non-blank text without a prefix, a search of the text in the
database or schema Find… would search, which opens or reuses that Find tab and searches its objects
at once; the menus give keys to a new console, closing
a tab, the next and previous tab, and the focus on the tree or the tab; a Query menu runs,
explains, cancels, commits and rolls back the console in front with its keys, and an Edit menu
undoes, redoes, finds, replaces, goes to a line, lays out and comments in its editor. Consoles and open workspace
query tabs are kept: a console's text, connection and database, and a query tab's id and last
target (with its text kept in `workspace.json` alone), are saved beside the workspace, each with
the group of the main window it was in, and reopened unconnected at the next start, the groups side
by side (their splits' directions and shares wait for rethinkj/ui#1236); each statement run from a console goes into its connection's history
(`history.json`, at most 1,000 a connection, owner-only), which History lists, searches, inserts
from and clears; Save to workspace saves a console's selection, or else its whole text, as a query
in its connection's folder in `workspace.json`. The
statement log, a panel below the tabs that starts collapsed and that the status line, the View menu,
the palette and its divider, by a double press or a drag, open at the height it had, lists what every connection sent, from the tree, a table's grid, the
estimates, the transactions, the consoles, the searches, the files run and the server monitor's
cancels and ends, with its time, connection, part, duration and outcome, and the chosen statement
whole in its dialect's colors; it filters by connection, part and outcome, searches, copies a
statement, clears, and can be turned off. A password in a statement or a MongoDB command is masked
before it is logged, and the log is kept beside the workspace (`statement-log.jsonl`, up to 8 MB and
one older file, owner-only), written in batches. A connection to MongoDB goes through its Java driver, downloaded as the JDBC
drivers are, with its parts beside it, and through a bridge of core's that is loaded beside the
driver; its host may name a DNS SRV record that lists the servers, as `mongodb+srv://` does, with TLS on by default and no
port; its user may be defined in a database other than `admin`, which it names (`authSource`); pasting a `mongodb://` or `mongodb+srv://` connection string into the connection dialog's Host field switches to MongoDB and fills its fields (keeping the password in the password field alone, naming unused options and further hosts in a note, and reporting an invalid string without echoing credentials); it
may be read-only, which sends only commands that read, as find, aggregate without `$out` or `$merge`
and counts, and refuses the others unsent. Its databases and collections show in the tree, with the
fields that a sample of their documents has and their indexes under an Indexes node; a collection opens in a tab as a grid of its fields,
read in pages, with a document or an array in a cell as Relaxed Extended JSON and a field a
document does not have as an empty cell, where a `null` shows NULL, or a page of documents at a
time as Relaxed Extended JSON or as a tree of their fields, with Filter and Sort fields (each one
shell document with colors and completion; blank or `{}` clears it; a date or `ObjectId()` without
an argument, as `ISODate()`, of the moment its text was applied or refreshed) above all three views
that narrow and order the documents and counts (with `_id: 1` appended as tie-breaker unless Sort names
`_id`, and no estimate while filtered), a Conditions… button beside Filter that opens the condition
builder with Exists / Does not exist, Not equal, OR, nested groups and subdocument field paths
sampled in the background (up to depth 3 and 200 paths), sortable and filterable grid headers (for fields without
`.` and not starting with `$`) that write their sort document into Sort and their typed header
filters (with chips above the view, joined to hand-written text with `$and`) into Filter, and Open
in console to add its `db.getCollection(…).find(…)` with the applied Filter and Sort to a console
as SQL's does, and Explain to explain that find, in the order the tab reads it, in a console of its
own. Its console runs
statements of the shell without JavaScript (`db.c.find(…)` with
its cursor's calls, `aggregate`, counts, `distinct`, the writes, indexes, `runCommand`, `use` and
`show`), shows their documents in
the same three ways, runs an aggregation up to the stage at the caret (Run to stage, its button,
Control+Alt+Enter, the Query menu or the palette), its pipeline cut where its tokens place that
stage, which only reads where the stages cut held `$out` or `$merge`, explains, by Explain or
Control+Shift+E, the find, aggregate that only reads, count or distinct at the caret with execution
statistics, without its history or its gutter's outcome, and shows above the reply of any explain,
as JSON, a line of its winning plan's stages, the indexes read, the keys and documents examined, the
documents returned and the time, with a collection scan marked (core's `document.PlanSummary`,
which reads the classic engine's plans, the slot-based engine's `queryPlan`, a sharded plan's, a
pipeline's stages after its `$cursor` or `$geoNearCursor`, with what a `$lookup` reads and its time
marked as estimated, and a sharded aggregate's shards and the stages that merge them, and says why a
run stopped before its end), its time limit put on the explain too, where alone the server keeps
it, also on a read-only connection, marks where a statement goes wrong in its own markup layer with its message
after its line, puts run and last-outcome markers in the gutter on each statement's first line, lays
its statements out with
Control+Alt+L, changing only white space, completes collections, methods, context-scoped operators
(query, update, aggregation stage, and expression, with signatures and documentation beside the
list) and fields including lazily sampled nested paths in quoted keys and `"$field"` aggregation
references, shows on a collection's name, by hover or Control+Q, the fields of a sample of its
documents with how many of them have each, and its indexes, opens it in a tab by Control+B or
Control+click, and
asks before an update or delete of every document; it has no transactions. "Server monitor", in a
connection's menu, the File menu or the palette, opens a tab with the server's sessions, variables,
status counters and who blocks whom, read on a session of its own at an interval that can be
changed and paused, and not while the tab is hidden, in grids whose typed headers sort and filter
them (ids and times as numbers), which holds across reads, as the selection does; a session's
statement is cancelled and a session ended after a question, never the monitor's own, and
credentials in other sessions' statements are masked. "Run SQL file…", in a connection's and a database's menu, the File menu or
the palette, runs a file chosen in the system's dialog against a connection of SQL, chosen as a
query's target is, and a database, on a session of its own: the file is read as it runs, never held
whole, its comments dropped as they end and a statement at most 16 Mi characters, as UTF-8, and split by the
console's rules, with the `DELIMITER` lines and `/*!…*/` comments of MySQL's and MariaDB's dumps
and the backslashes of the `sql_mode` a statement sets;
the rows after PostgreSQL's `COPY … FROM stdin` go through the driver's copy API as they are read,
psql's `\restrict` and `\unrestrict` are skipped and its other backslash commands refused, which
stops the run. On an error it stops or goes on, optionally in one transaction, which an error or a
cancel rolls back, which refuses a statement of the file that begins or ends a transaction, and
on MySQL and MariaDB a `CALL` or `EXECUTE`, whose SQL may commit unseen, and
which the dialog says does not cover DDL where the server commits it by itself; it shows the bytes
and statements run, cancels at any point, also while its session connects, can be hidden behind the
status line, which counts a run in one transaction as uncommitted work, says in a desktop
notification that a hidden run ended, and ends with the failed statements and their lines, passwords
masked, and the server's words on a copy withheld. Its statements go into the statement log, not the
history; disconnecting, changing or deleting its connection and Exit cancel it, after a question
where it runs in one transaction; a transaction's end in doubt and a session's closing that fails go
to the notices, which keeps Exit open. A schema, or a database on MySQL and MariaDB, has a Routines
node after its tables, read when opened, with its functions and procedures, their argument types and
what they return, overloads apart by their arguments; a routine opens in a tab of its own with its
source, the server's CREATE statement (`pg_get_functiondef`, `SHOW CREATE`, with `OR REPLACE` on
MariaDB), in the console's colors and read-only until Edit. Save, New function or procedure (from
the dialect's template) and Drop show their statements first and run on a session opened for the
change alone, never the tree's, sending the editor's text as one statement whatever its body holds;
MySQL, which cannot replace a routine in one step, tries the text under a name of its own first,
then drops the routine and creates it, and creates it again from its source where the new one fails,
without its definer where the user may not name it, the source staying in the tab where that fails
too; the session is set first to the sql_mode the routine was created under, on MariaDB too; Save is
open once the text has edits, by Control+S too, an edited tab asks before it closes, at Exit and
before its connection is deleted, a change runs to its end once the tab closes, which Exit waits for
and whose failure goes to the notices, and Cancel stops it only before its DROP; the tree reads the
routines again after a change, and a read-only connection offers none of them and sends none.
PostgreSQL's routines of an extension are left out. Run asks a value or NULL for each argument, a
value where the type has no empty one, is off for what a call alone cannot run, as PostgreSQL's
aggregates, window and trigger functions, and opens a console on the routine's database that runs
the call (`SELECT * FROM f(…)`, `SELECT f(…)`, `CALL p(…)`, OUT values through session variables on
MySQL and MariaDB) with the values bound, which the console keeps for those statements while their
text is unchanged.
"Find…", in a database's or schema's menu, the File menu (Control+Shift+F)
or the palette, opens a tab that searches it: from the File menu and the palette the database or
schema of the tree's selection (of a connection, the database its profile names or that it
connected to), else of the tab in front, a table's, a console's current database, a view's, a
routine's, Compare data's table, Copy tables' source or the server monitor's database, of a
connected connection; where none is known, the palette asks in steps of its own for a connected
connection and then one of its databases or schemas that the tree has read. The tab, which takes a
text to start with, searches on a session of its own, read-only at a server of SQL
as the tree's, as contains, equals or a pattern, Java's or, in data, the server's, case sensitive
or not: in its objects, the names of its tables, views and columns, read anew for the search, and
of its routines and triggers, and the texts of its views, routines and triggers, of which opening
one selects it in the tree, reading anew what lacks it, or shows its definition, read-only, at the
match in a console that neither runs it, nor is kept, nor takes Open in console; or in its data,
whose tables it lists first with the server's estimates of their rows and size, a partition within
its table, the views not chosen, and then searches one after another, in one query each over the
columns that can hold the value, text for a text by the conditions of a table's filters, numbers for
a number, compared in the column's type, and the others as their text where chosen, with its
progress and a cancel, counting at most 1,000 matching rows of a table, which shows as "1,000+";
opening a column's hits opens its table's tab with the condition that counted them in WHERE, or a
collection's in Filter, as a foreign key's rows open. On MongoDB it finds the collections and the
fields of a sample of their documents by name, a collection the user may not read by its name
alone, and their values by `$regex` over the string fields, nested ones included, or equality for
a number, which the server counts in one aggregation, also on a read-only connection; a name with
a dot or starting with `$` is no field of it. A session of a search or a server monitor that fails
to close says so in the notices.
"Export to SQL…", in a database's or schema's menu, the File menu or the
palette, opens a dialog with the objects of a server of SQL, its tables, views, sequences, routines
and triggers, all checked, filtered by name, with All and None per schema and each table's
estimated rows and size, and writes those checked to a file chosen: structure and data, structure
only or data only, with `DROP … IF EXISTS`, `CREATE SCHEMA` or `DATABASE`, a transaction around the
rows, rows per `INSERT`, the indexes and foreign keys after the rows, and on MariaDB and MySQL
`FOREIGN_KEY_CHECKS = 0`. It reads on a session of its own, read-only at the server, in one
read-only snapshot, the definitions as `SHOW CREATE` gives them on MariaDB and MySQL and as built
from PostgreSQL's catalog, with its row security and policies and its constraints that are not valid
after the rows, in the order of what each needs, and the rows streamed as `INSERT`s of many rows; of
the data alone, PostgreSQL's file turns off the tables' triggers, forced row security and
constraints that are not valid, and the keys of tables that refer to each other in a circle, around
the rows, and MariaDB's and MySQL's turns off the checks of such keys and refuses a table with
triggers, which the dialog says before; it shows how far it is and can be cancelled, writes beside
the file until whole, so that a cancelled or failed export leaves it as it was, and closes its
session as the monitor does, with what a failed closing says among the notices.
"Copy tables…", in a connection's, a database's or a schema's menu, the
File menu or the palette, opens a tab that copies the rows of the tables checked of a database or
schema of a server of SQL into the tables of the same names, or of the name typed per table, of
another connection, database or schema of the same provider, or beside themselves under other
names, on a session of its own for each end, creating a table the target lacks, or all anew after
dropping them where asked, from core's definition of it (columns, defaults, identity, keys and
checks; a `serial` its own sequence with the source's options and nullability; its constraints
unnamed under another name or where another table of the target holds their names; on PostgreSQL
its row security on before the rows) with its indexes, then foreign keys (to the run's tables as
the target names them) and policies added once all rows are in, each table's in a transaction of
its own: columns by name (one the
target lacks fails the table, as do two that would go into one, one it generates gets no value,
PostgreSQL's sequences are set past what was copied in their direction, never back), per table stop
where the target has rows, empty it first (in its copy's transaction, refused where another table's
key would cascade) or append, each table read in one statement in its key's order and written in
multi-row `INSERT`s of a batch of at most 8 MB (or half of `max_allowed_packet`), never a table
whole, committed per table or per batch, ordered by the target's foreign keys (tables there before
in a circle, or that refer to themselves, written on MariaDB and MySQL with the session's
`foreign_key_checks` off for that table alone, as the dialect's `keyChecks` says, their keys then
checked by core before the table's one commit or, to a table of its circle written later, once all
are written, and on PostgreSQL failing with why), with what every table needs read before anything is written; it shows each table's rows and those of all, cancels at any
point, asks before Close, Exit, Disconnect and a change of a connection end a copy that runs, stops
at an error, skips the table unless its rollback failed, or skips a row the target refuses (each
batch within a savepoint, row by row where it fails), listing the first 1,000 with their table,
place, key and the server's words, passwords masked, lists what failed, refuses a read-only target
before anything is sent and a table copied into itself or into one the run reads, and reads the
target's tree again where it created tables.
Export data…, in the menu of a table, a view, a schema or a database
without schemas on a server of SQL, in the File menu and the palette, writes the tables and views
checked, each into a file of its own in a folder the system's dialog chooses, as CSV or TSV (with
delimiter, quote, quoting, header, NULL's text, encoding and line ends) or JSON as an array or as
lines, with the columns of a single table chosen; values go whole as the server gives them, moments
in ISO 8601 in UTC with their offset and binary data in hex, read in one streamed statement on a
session of its own, read-only at the server, and written as they come into a file beside the one
asked for, which takes its place only once whole, with progress and cancel. Import data…, in a
table's menu, the File menu and the palette, reads a CSV or TSV file into the table, with a preview
of its first rows as the options read them and each column of the table given a column of the file
or left to its default, keeping the table's rows or deleting them first, in multi-row `INSERT`s of a
batch size in one transaction or one per batch, stopping at a row that fails or skipping it, found
by savepoints and listed by its line, on a session of its own; a read-only connection, and a table
whose storage keeps no transactions, as MyISAM's, refuse it before anything is sent, and a cancel
shows what was committed once the session has rolled back or committed. A view of a server
of SQL opens its definition in a tab of its own ("Definition" in its menu, Shift+Enter, the File
menu or the palette): the statements that create it as the server has them, with MariaDB's and
MySQL's definer, which the export leaves out, laid out, read-only until Edit, in an editor with the
console's colors and completions, beside what it uses and what uses it (from `pg_depend` on
PostgreSQL, from the qualified names of `information_schema.VIEWS` on MariaDB and MySQL), each table
or view of them opened by a press. Save, its button or Control+S, shows its `CREATE OR REPLACE VIEW`
before it runs, in one transaction on PostgreSQL where it is several statements, with what takes
from the view a comment or a column's default that the text no longer sets, and refuses a text that
creates a view of another name; where PostgreSQL keeps the view's columns, it asks to drop and
create it in one transaction, which gives it back its owner, triggers, rules, comments and columns'
defaults and says that privileges are lost, unless something uses it, which it names. "New view…",
in a database's or schema's menu or the File menu, takes a schema, a name and a `SELECT`, shown as
its `CREATE VIEW`; "Drop view…" drops the view alone, and where the server refuses as something
depends on it, shows what the server names and asks to drop that with it (`CASCADE`); MariaDB and
MySQL leave what used it without it, which it names. PostgreSQL's materialized views stand apart in
the tree, with their own icon and kind, are dropped, created and, where they held rows, refreshed
when saved, with their owner, comments, tablespace and access method, and refresh their rows after a
question, `CONCURRENTLY` where they hold rows and a unique index of columns allows it. The tab reads
on the tree's connection, which only reads, and changes on the connection's own for changes of
views, one per database on PostgreSQL, which closes with the tree's connection; a change that runs
can be cancelled, and Exit cancels it and waits for that connection to close, as for a console's.
Edits not saved ask before the tab, its window, its connection or HooriDB closes. The tree reads the
schema or database again after a change, and a read-only connection changes no view: its items are
off and core sends nothing. Run from its app image,
HooriDB looks for a newer GitHub release at each start, in the channel Settings chooses, Stable or
Nightly (at first that of its own version), downloads it, shows its highlights and change count in a
tooltip while its notice is hovered, and restarts into it through its own Exit when asked; the new
version confirms once its window has shown its first frame, and the updater's helper puts the old
version back where it does not, and a version put back is not offered again until a higher one comes
out. Help, About HooriDB shows the version that runs, its channel of
updates, its authors, license and website. Started from the unpacked Linux bundle, it puts itself
into the application menu, which gives its windows their icon in the dock. The main window's
placement, the sidebar's width and the statement log's open state, height and detail split are kept
(`ui-state.json`). The theme, System, Light or Dark, where System follows the
computer's scheme, is kept in `settings.json`, read before the first frame, with the accent, the
rows' density, whether a console marks the word at the caret, the case of SQL keywords it completes,
whether Open in console reuses an open console, whether new connections save passwords in the
keyring, TypeScript formatting and MongoDB sample defaults, CSV/TSV, batch size and SQL export
defaults, Claude Code global scope, and whether the start looks for an update. File, Settings…
(Control+,, or the palette) opens or raises a modeless settings window over the shared state, with
search, modified-only filtering, back/forward history and grouped pages General, Appearance, Editor,
TypeScript types, Databases, Import & export, Drivers, History & log and Agents, where every change
applies at once, a changed row can be reset and each settings page has Restore defaults. A console's result of a SELECT on one table that core finds
editable, and a SQL table's tab, can be edited: a row named by its primary key, else by the first
unique key by name of `NOT NULL` columns, not partial nor of a nondeterministic collation, else, where the table has no primary key at
all (one the catalog lists whose columns privileges hide keeps it read-only, though MariaDB lists
no index to a user of column privileges alone), by all its values, each compared
exactly, whose exact copy makes a change meet two rows and write nothing; changed cells are marked, a
table's tab also stages new rows (with empty cells taking their server `DEFAULT`, distinct from
`NULL`) and rows marked for deletion until committed, Revert takes back the selection or all, and
Commit… shows the UPDATEs, DELETEs and INSERTs in a DML Preview and writes them all or nothing on a
connection of its own, after the console's question where its transaction may be open; a table's
tab keeps edited and deleted rows across dropped pages, reads the table anew after an insert, a
delete or a key change, and after any commit where it has no primary key, and asks before Refresh or a changed WHERE or ORDER BY. A collection's tab
on a writable connection edits, inserts, copies (without its `_id`) and deletes one document at a
time, from any of its three views, in a dialog of the shell's notation with the console's colors,
completion and error marks; it opens only a document whose text reads back as the same document,
shows the command before it is sent on the writer's connection, writes nothing over a document that
changed since it was read (`$expr` equal to the document read, which a type alone changed at an
equal value still matches) and says so, and reads the collection anew. Compare data, in a SQL
table's menu, the File menu or the palette, opens a tab that compares its rows with those of a table
the tree read of a connected connection of the same provider, the target: columns matched by name,
rows paired by the primary key or a unique key of `NOT NULL` columns, not partial, both have, a
column left out where the target cannot hold the source's values or its server computes them or
always generates them as an identity (but for the key's, which a new row gives with `OVERRIDING
SYSTEM VALUE`), as its catalog says, and both read whole, of the rows for which a `WHERE`
condition typed with completion holds, sent as a table tab's is, in that key's order, a portion at
a time, on read-only sessions of the tab's own, text keys by their code points rather than the
server's collation, so that a key out of that order stops it rather than pairing the wrong rows; it
counts rows only in the source, only in the target, different and equal, shows the differences
1,000 a page, each page read anew, row by row with the cells that differ marked and long values
cut, and, after a preview of the statements, makes the target equal as far as chosen (insert,
update, delete, each as a whole, and rows one by one with a check box), of the rows the condition
compared, read anew and written in batches of one kind in one transaction on a
session that opens for it, deletions, then updates, then new rows, with progress and cancel, which
a commit that has begun no longer takes: what came of it shows, or goes to the notices where the
tab closed; or it writes those statements in that order to a file as a script, which runs on each
server; a read-only target is compared, not changed. Nothing else can be edited yet. "TypeScript types",
in the tree's menu of a schema, a database without schemas, a table or a view, the File menu or the
palette, opens a tab with a declaration per table and view and a property per column, its type named
by the dialect from the catalog's (PostgreSQL's enums as unions and its domains as their base type,
MySQL's and MariaDB's `enum` from `COLUMN_TYPE`, `unknown` for what it does not know) and comments as
JSDoc, read on a read-only session of its own and written by core's `types.TypeScript` behind a seam
per language, in TypeScript's colors, to copy or save as a `.ts` file; its options (interface or
type, export, NULL as `| null` or `?`, how `bigint`, decimals, dates and MongoDB's ids are written)
live in Settings (`settings.json`) and apply at once to open tabs. On MongoDB, from a database's or a
collection's menu, the types of each collection are inferred by core's `types.DocumentTypes` from
a sample of its documents (100 to 100,000 at random by `$sample`, or all), which
`types.CollectionSample` reads in batches of 500 on the tab's own session, keeping the types and
dropping the documents: a field some documents lack is optional, several types a union, a
subdocument an object in its place and one of more than 100 names a `Record`, at most 10,000
names in all; the declarations
grow with each batch, with progress and Stop, which keeps what was read.
"ER diagram", in the tree's menu of a SQL table, a schema, or a database without schemas, the
File menu or the palette (never for views, foreign tables, PostgreSQL databases or MongoDB), opens
a tab that reads on a read-only session of its own either the table's foreign-key neighborhood (hop
1 in both directions, further hops outgoing only, depth 1–3 with default 2, at most 50 tables cut
deterministically, across schemas on PostgreSQL and databases on MariaDB and MySQL where the start
table's database takes the empty frame name) or the regular tables of that schema or database sorted
by name (at most 100 tables, no depth, foreign keys among them), reading each hop's new tables and a
container's tables in batched catalog queries per container (falling back per table where a batch
fails with a non-fatal error), naming the first 10 cut tables and a count of the rest and any
unreadable ones, with progress and Cancel while reading (restoring the previous diagram if there was
one, else an empty state with Try again), and shows it with `ErDiagram` in a wider `ErStyle` (300 px
cards, the dialect's short column types, column defaults read from the catalog, non-primary indexes,
unique single-column non-partial indexes marked on their columns, one bar holding Depth for table
diagrams, Diagram of selected to open the selected table's own ER diagram tab, Refresh, Save to
workspace… and Export PNG… via `ErDiagram.png`, zoom controls in the footer, fitting only on first
load and depth changes, selecting the start table on open and opening a table's rows on double press
or Space); "Save to workspace…" keeps it as a `Workspace.Diagram` entry (with an empty table for a
schema or database diagram) in `workspace.json` (version 2, while version 1 stays readable) in its
connection's folder, autosaving depth, pinned positions and modes (preserving pins and modes of
tables outside the current depth), with Open (connecting its connection as the tree does, one tab
per diagram; open saved diagram tabs are kept in `consoles.json` and reopened unconnected at the
next start), Rename…, Duplicate, Move to…, Delete…, dragging, folder delete counts and tab closing,
and palette lookup, while a deleted connection leaves its diagrams whose tabs say the connection is
gone.
"Check NOT NULL", in the tree's menu of a SQL table, a schema or a database without schemas, the
File menu or the palette, opens a tab that finds the nullable columns that hold no NULL and so could
be made `NOT NULL`: on a read-only session of its own it lists the regular and partitioned tables
with their estimated rows and size and their nullable columns, without generated ones and, on
PostgreSQL, those a domain keeps from NULL, each with its default, and leaves a table unchecked by
default above 1,000,000 estimated rows or, where the server has no estimate of its rows, 256 MiB.
It checks the tables chosen one after another and settles each column as cheaply as it can: a
foreign key with `SET NULL` blocks it, statistics that saw NULLs rule it out (unless asked to check
anyway, or an index answers), a valid, visible, non-partial B-tree index that it leads answers
`IS NULL` at once, a probe of the first 10,000 rows that reads only whether each value is NULL
rules out more, and one `SELECT count(*), count(c1), …` reads a table at most once for all columns
left. Each statement has the time limit chosen in the tab (`statement_timeout`,
`MAX_EXECUTION_TIME`, `max_statement_time`), past which the table's columns are not checked; it
shows its progress, cancels at any point, and each column ends as could be NOT NULL (by scan or by
index), empty table, blocked by a foreign key, has NULLs (their count, or as the probe, an index or
the statistics found them), or not checked, as of the check. It writes no `ALTER`.
An MCP server for agents, off until Settings' Agents page turns it on, listens on `127.0.0.1` at
`/mcp` on a port it keeps (or, where that page asks, on every interface with any host, for a client
in WSL, whose Claude Code command then names WSL's default gateway; a switch adds that command for
all projects), for a bearer token of 256 bits in an owner-only `mcp-token` beside the workspace,
refusing another host or an origin, a body over 1 MiB or read over 10 s and more than 16 requests
at once, and closing a connection whose request has not come whole in 20 s, the body's 10 s
within them, and those past 64, idle ones included, as the JDK's server does by the properties
`sun.net.httpserver.maxReqTime` and `jdk.httpserver.maxConnections`, which `McpServer` sets
where the JVM's launch did not, and one whose answer has not been written in 30 s, as to a client
that stops reading it, which frees its slot; it speaks MCP 2025-11-25 and the stateless 2026-07-28, advertising the
`io.modelcontextprotocol/skills` extension and the `resources` capability it needs (without
directory reads) on 2026-07-28 alone (`skills/list`, `skills/get`, `resources/list` and
`resources/read` serving the static `hooridb` skill and its PostgreSQL, MariaDB/MySQL and MongoDB
references from core's class path with computed byte sizes, SHA-256 digests and cache fields, while
2025-11-25 advertises none of it and relies on the tool descriptions alone), and its tools
`open_session`, `end_session`, `list_connections`, `list_objects`, `describe`, `query`, `execute`,
`commit`, `rollback` and `await_approval`, see only the connections whose profile sets Agents to
Read only or Read and write (at most Read only for a read-only one), never their host, port, user or
password. An agent session's first request for a connection places a card at the top of the Agents
tab (with the waiting count in its title, a rail badge, a status-line count, and while HooriDB is in
the background a desktop notification and taskbar attention, without bringing the tab forward or
taking focus, and with Approve not bound to Enter) asking to use it; Approve connects it as the tree
does (driver download and password dialog included) and lets the session browse its catalog on the
tree's read-only lanes (`list_objects` for databases, schemas, tables, views and MongoDB
collections; `describe` for SQL columns, foreign keys and indexes, or MongoDB sampled fields and
indexes), or, where that first request is an `execute`, connects it and runs the statement the card
shows, while Reject returns an error with an optional one-line reason unsent. `query` accepts one
plain-read SQL statement (`Reads.single`, `Reads.plain`; `USE`, `SET`, transaction control and
writes refused unsent) or one read-only MongoDB shell statement (`Script.split`; `use` and writes
refused unsent, and for `execute` too a raw command that opens a cursor, a raw `bulkWrite` and what controls a client's
session or transaction, `Commands.controlsSession`; read once as a `Script.Parsed` when asked, whose
card names the database it runs on, as `getSiblingDB` names it, and which is what runs) and runs it on a read-only lane of the agent session's own (per database where the
server needs one, opened with local-file loading off on SQL, as MariaDB Connector/J's
`allowLocalInfile=false`, and with `profile.withReadOnly(true)` on MongoDB so `Commands.reads` gates
it also on Read and write connections, and closed bounded with failures to the notices on session
end, revocation, server off and Exit): on SQL through `Execution` with `readOnly` and
`Purpose.AGENT` in a transaction rolled back at its end (closing and replacing the lane where
rollback fails), on MongoDB through `DocumentRun` with `Purpose.AGENT` returning Relaxed Extended
JSON (`ExtendedJson`), both bounded to 100 rows by default (at most 1,000), 1,000 characters per
cell (on MongoDB a field's whole document or array, and the history's grid at 50 fields), 256 KiB per response enforced while building and 60 s per statement, with truncated cursors
closed and marked, SQL exact numbers beyond a double as strings, moments in ISO 8601 and binary as
hex; every read asks on a card showing its colored SQL or MongoDB shell statement, classifier
warnings, repeat notice where the same statement ran earlier in the session, on SQL a reminder that
a function a `SELECT` calls may still act, and "Allow reads of this connection for this session"
(which on MongoDB covers what `Commands.reads` lets through), ending with the session or revocation.
A connection of SQL exposed to agents may approve their plain `SELECT`s without asking, its YOLO, a
switch in the connection dialog's Security & access tab below Agents (`agentsAutoApprove` in
`workspace.json`, off with Agents) marked in the theme's danger colors while on: a `query` that
core's `Reads.select` finds a `SELECT` itself, with its joins, subqueries and set operations, and
without `INTO`, a locking clause
(`FOR UPDATE`, `FOR SHARE`, `LOCK IN SHARE MODE`), an assignment or a leading `WITH`, `SHOW`,
`VALUES`, `TABLE` or parenthesis, runs as an Approve would, also one waiting as YOLO is turned on,
and its action and the session's connection carry a YOLO badge; every other query, MongoDB's, the
first use of the connection by `list_objects` or `describe`, `execute` and `commit` still ask.
On connections with Agents set to Read and write (and not read-only), `execute` runs one statement
on the agent session's one writable lane per connection: on SQL (local-file loading off, auto-commit
off and never Auto-commit, pinned to the database of its first statement, `Purpose.AGENT` for
statements and `Purpose.TRANSACTION` for commit and rollback), refusing transaction control,
statements that may end a transaction unseen, `LOCK`/`UNLOCK TABLES`, SQL `USE`, multiple statements
and implicit-commit statements while the transaction holds statements unsent (covering the full
MariaDB and MySQL implicit-commit list, shared with `FileRun`); every SQL `execute` asks on a card
with colored SQL, classifier warnings (`EveryRow`, commits implicitly), the transaction's state, and
on MariaDB and MySQL a note that a non-transactional storage engine takes a write at once; on
MongoDB, `execute` runs one non-`use` shell statement (`Script.split`) through `DocumentRun` under
`Purpose.AGENT` (passwords masked via `DocumentDialect.secretFields`) taking effect at once with no
shell sessions or transactions, each asking on a card with colored shell syntax saying it cannot be
rolled back and marking changes of every document (`Commands.every`), telling what a write that
failed part way changed before, and settling, within the bound of a session's closing, before a
teardown closes its lane, past which its outcome is unknown, while `commit` and `rollback` on
MongoDB withdraw any waiting request of that connection and answer that there is no transaction. On SQL, `commit` asks on a card
listing every statement of the transaction (re-asking if a statement was added meanwhile), checks
server transaction status before sending `COMMIT`, and reports an uncertain outcome once without
repeating it, also in the notices; `rollback` needs no approval, waits for a running `execute` to
settle, is refused while a `commit` runs, and both `commit` and `rollback` (and the Agents tab's
Commit and Rollback buttons, disabled while busy) withdraw any waiting request of that connection.
At most one request per session waits or runs (except `commit` and `rollback`), a waiting approval
holds no lane, connection or background task and expires after 10 minutes, calls answer within ~50 s
with their outcome or `pending (request n)` for `await_approval` (whose retries return the same
outcome once), 2025-11-25 `notifications/cancelled` withdraws a waiting request or cancels a running
read without interrupting a running write or commit, and open or possibly open agent transactions
count in the status line's uncommitted work and make `Agents` a `Guard.Guarded` (opening the Agents
tab): Exit, turning the server off, Regenerate, Disconnect, a change or deletion of the connection,
and lowering its Agents first pause taking and dispatching requests for what they affect, then ask;
cancelled they resume, and confirmed they reject undispatched requests, let running writes settle,
roll back and close (Exit within its bound, failures to the notices). The Agents tab (at most one,
opened or raised by the rail's Agents button, the status line and the desktop notification, and not
kept across restarts) and the status line show the server, waiting cards and agent sessions, each
with its read grants, its transaction state and Commit/Rollback controls, its password-masked action
history and a read-only grid of the rows sent to the agent for its last 20 row-returning actions
kept in memory until the session ends, which rolls back any open transaction (never committing) on
`end_session`, 2025-11-25 `DELETE`, End, server off, Regenerate or Exit, while idle expiry skips
sessions with an open or possibly open transaction.

- Later home: https://db.hoori.dev
- License: MIT, as rethinkj UI's and rethinkj Updater's ([LICENSE](LICENSE)). The bundle carries it
  in `legal/`, beside the licenses of what it ships.
- Base package and Maven group: `dev.hoori.db`

## Targets

- Desktop only: Windows 11 or later and Linux, on x64. macOS, web and mobile are not targets.
- JDK 25 and Maven 3.9 or later. There is no Maven Wrapper.

## Build and run

```sh
mvn verify                                # build and test everything
mvn -q -pl app -am compile exec:exec      # start the app in a window
mvn spotless:apply                        # format the Java code
mvn -Pbundle verify                       # the release bundle of this platform (see "Releasing")
```

The first build downloads the UI framework from Maven Central's snapshot repository and needs
network access. It builds nothing native: the framework's native libraries come packaged in a JAR
per platform, which a profile of `app/pom.xml` picks by operating system.

With `-Dargs="--script <file> --out <folder>"` the app runs a script instead of opening a window and
writes images and element trees into the folder, with paths relative to the folder Maven was started
in (see "Testing"). A script never touches the user's own connections or keyring: it starts from a
new temporary folder and has no keyring, or with `--config <folder>` from the workspace in that
folder. It has no drivers either and never downloads one, so it cannot test a connection; tests give
the app a made-up repository and server (`FakeDrivers`).

In the app image, where alone it updates itself, the system property `hooridb.releases`, as in
`JAVA_TOOL_OPTIONS=-Dhooridb.releases=http://127.0.0.1:8000/`, has HooriDB read its releases from
that GitHub-compatible REST API instead of api.github.com, to try updates between two local bundles.

## Modules

| Directory | Artifact       | Base package        | Purpose                                                                                         |
| --------- | -------------- | ------------------- | ----------------------------------------------------------------------------------------------- |
| `core/`   | `hooridb-core` | `dev.hoori.db.core` | Connections, metadata and queries. No user interface: nothing here depends on the UI framework. |
| `app/`    | `hooridb-app`  | `dev.hoori.db.app`  | The desktop app: state, views and windows. `dev.hoori.db.app.HooriDb` is its `main`.            |

- Dependencies point one way: `app` depends on `core`, never the reverse. What can be tested without
  a window or a view belongs in `core`.
- A new module gets the directory `<name>/`, the artifactId `hooridb-<name>` and the base package
  `dev.hoori.db.<name>`, and is listed under `<modules>` in the root `pom.xml`.
- Shared build configuration (Java release, plugin and dependency versions) belongs in the root
  `pom.xml`; a module's POM declares only what is specific to it. Plugin versions are pinned there,
  so that every machine builds with the same ones.

## The UI framework

- Documentation: https://ui.rethinkj.com. For agents, https://ui.rethinkj.com/llms.txt lists every
  page as Markdown and https://ui.rethinkj.com/llms-full.txt holds them all. Read the page of a
  component before using it. Source: https://github.com/rethinkj/ui.
- The framework has no release yet. A property per artifact in the root `pom.xml`, such as
  `rethinkj-ui-kit.version`, names its SNAPSHOT, which changes with each push to its main branch;
  Maven looks for a newer one once a day, and `mvn -U verify` looks now. Its API still changes, so a
  build that worked yesterday may need a small change today.
- How an app is made with it: a state object and a function from that state to a tree of elements.
  Handlers change the state, and the view is built again after each input. There are no observable
  properties and no listeners.
- Components of its kit read the theme from `Theme.CURRENT`, which the app provides from the state's
  theme, and use only its tokens. Views here do the same: each reads `Theme.CURRENT.get()` once at
  its top into a local that its lambdas capture, and takes no theme as a parameter; handlers,
  background work and posted tasks run outside a build and read the state's `theme` instead. No
  color, size or font of their own where the theme has a token. The app's own color, for its icon,
  is `HooriDb.COLOR`.
- HooriDB is the framework's first real app. Where the framework lacks something or does something
  wrong, say so, with the smallest case that shows it, instead of building around it here; such
  things are fixed in the framework.
- Sort each such finding before reporting it. General: any app made with the framework would meet
  it; it is reported upstream to the framework, and the work here that waits for it is linked to the
  report. Specific to HooriDB: it makes sense only in a database tool; it is built here from the
  kit's parts, and if that needs a hook in the framework, the hook is the general wish.

## How the code is written

- Data are records: a connection's profile, a table, a column, a row of a result. The app's state is
  an ordinary mutable class that holds them, and a handler replaces a record with a new one. Records
  come back safely from other threads, compare with `equals` (which is how a form knows that it has
  changes), and work with `switch` over sealed interfaces.
- Nothing that talks to a database, the file system or the network runs on the app's thread. Such
  work goes through `App.background`, gets only values in its closure (never the state or elements),
  and its result arrives as a posted task. A view shows that it is waiting, and closing what asked
  cancels the work.
- Typed values, not strings: enums and records in choices, the kit's `Format` for numbers and dates
  in fields and grid columns, and `Editing` with a `Part` constant per field for a form over a
  record.
- What a provider does its own way (SQL, driver behavior, error codes, lexical rules) lives in its
  dialect, `provider.dialect()`: `dev.hoori.db.core.dialect`, and beside a package that the code
  needs private members of, as `data/*Rows`, `definition/*Definitions` and `*Views`, and
  `dump/*Dump`. Logic code does not name providers; it asks the dialect for a trait named for the
  behavior. What every provider has is `provider.traits()`; a server of
  documents has a `DocumentDialect`, `provider.documents()`, in place of a `Dialect`, and code of core
  that serves both asks `provider.keepsDocuments()` or switches over the two. The app chooses once,
  with `Language.of(provider)`, a sealed `Language`, `Sql` or `Shell`, which the console, its
  completions (`SqlCompletion`, `ShellCompletion`) and a table's tab ask or switch over; what differs
  in connecting, as the dialog's fields, switches over `provider.traits()`.
- Every statement and command that core sends goes through `dev.hoori.db.core.log.Journal`, with
  its purpose, which records it for the recorder a caller bound and masks a password first, as the
  dialect's `passwordWords` and `DocumentDialect.secretFields` say; a new send goes through it too.
  The app binds it per call on a lane's link (`Recorded`), so recording never waits for the disk;
  it binds none for the server monitor's reads, which repeat every few seconds and would fill the
  log, only for its cancels and ends (`Purpose.MONITOR`).
- The shell's syntax is lexed in one place, core's `dev.hoori.db.core.document.Lexer`: splitting
  statements (`Script.split`, `Statements`), reading them (`Shell`), coloring (`ShellSyntax`, which
  maps its tokens to `Theme.Code`), laying out (`Layout`, which Control+Alt+L runs) and completing
  (`Suggestions`) all go by its tokens. A console reads each statement once, as a `Script.Parsed`,
  when it takes it to run; the constructors of values are named once, in `Shell`.
- A file of SQL is split by the same rules as the console's text: core's `sql.StatementReader`
  scans a window of it at a time with `Statements`, and what the server's own client reads beyond
  SQL, psql's backslash commands and the rows of a `COPY … FROM STDIN`, the dialect's `client()`
  says, whose `copyIn` reaches pgjdbc's copy API by reflection. `execution.FileRun` runs it on a
  `FileRun.Target`, over JDBC in core and through `Link.runFile` in the app.
- A routine's own SQL is its dialect's `routines()`: the catalog query of its functions and
  procedures with their parameters, the read of its source, its drop, its call with values to bind
  (`routine.Call`) and the template of a new one. `catalog.Catalog` reads routines and a source as
  it reads tables; `routine.Routines` says what Save and Drop send and sends it with `Execution`,
  under `Purpose.DEFINITION`, refusing it unsent on a read-only connection; `Execution` binds a
  call's values to its `?` as text, which the server reads as each parameter's type, and records the
  text alone. `sql.RoutineHead` reads a CREATE statement's kind, name and definer, by which Save
  refuses a text of another routine where the dialect drops first (`dropFirst`), and writes its
  trial under another name and its source without its definer; a source (`Routine.Source`) carries
  the statements that set a session as the routine was created. `Routines.Applying` cancels a
  change until its DROP.
- No MongoDB driver is on the class path. Core compiles its bridge,
  `dev.hoori.db.core.document.mongo`, against the driver as a provided dependency, and `DriverStore`
  defines that package's classes from core's file in the downloaded driver's class loader, where
  they see the driver and core; the bridge speaks to core in core's values alone (`Document`,
  `Bson`) and names none of the driver's classes in `MongoBridge` itself, so that it loads beside
  any JAR. Every command goes through `DocumentSession.command`, which is where a read-only
  connection refuses what `Commands.reads` does not let through. A read-only connection to a server
  of SQL is made so by `Connector.open`, with the dialect's `connecting().readOnly()`, and its
  `Execution` does not send what `ReadWrite` finds may turn that off.
- Credentials never go into logs, exceptions' messages, element trees or stored images.
- Code, comments, messages and docs are in American English, as the UI framework's are: color, gray,
  catalog, behavior, initialize. "Cancelled" stays as Java writes it.

### What SonarCloud checks

SonarCloud analyzes every pull request, and its quality gate fails on a handful of new code smells.
These are the rules that new code has broken most often; code is written so that they hold from the
start, not fixed in a review round after it:

- A method's cognitive complexity stays at 15 or below (S3776): deep nesting, long chains of `if`
  and `else`, and loops within loops go into methods of their own.
- A string literal used three times or more in a class is a constant (S1192).
- A local variable or parameter does not take the name of a field of its class (S1117).
- No ternary inside another (S3358): the inner one becomes a statement, a `switch` or a method.
- No `RuntimeException`, `Exception` or `Throwable` thrown as such (S112): a specific exception of
  the JDK or one of our own.
- A method is not named like a field or constant of its class in another case, such as `title()`
  beside `TITLE` (S1845).
- Text of several lines, such as SQL, is a text block, not strings joined with `+` (S6126).
- A loop has at most one `break` or `continue` (S135).
- No parameter that the method does not use (S1172), unless a signature it must keep asks for it,
  as an override's or a method reference's does; Java has no `_` for a method's parameter. No
  `throws` of a checked exception that the method cannot throw (S1130).
- The language's newer forms where they fit: a record pattern instead of a pattern variable whose
  accessors are called (S6878), a `when` guard instead of an `if` at the top of a `case` (S6916),
  and `_` for a local variable, a lambda's parameter, a pattern or a caught exception that is not
  used (S7467).
- A method with an empty body says why in a comment (S1186), and a method that returns a
  collection returns an empty one, never `null` (S1168).
- A class depends on at most 20 types of its own package (S6539). `State` is at that limit: what it
  would need more of goes into a type that it holds.
- A test waits on a gate, `await` or a condition, not `Thread.sleep` (S2925), except where the time
  itself is what it tests.

## Testing

- Views are tested without a window: `Script.run(text, app, folder)` drives the app with steps such
  as `press role=button label="Connect"`, `type "…"`, `key Enter`, `frame` and `snap <name>`, and
  writes `<name>.png` and `<name>.tree.txt`. A test asserts on the tree, which says what is
  selected, checked, focused, disabled, busy or invalid, and looks at the image only where the look
  is the point. `HooriDbTest` is the first such test; the framework's documentation has every step
  under "Testing and agents".
- Selectors go by role and label, as a person would find a control, so every control that can be
  pressed or typed into has a label.
- An element fades in when it appears new in a parent that was already there, and fades out when it
  leaves; a selector does not find it meanwhile. So a script runs `advance 1` and `frame` after a
  dialog or a menu opens or closes, and after a part of an open view is replaced by another, such as
  a progress line by a callout or a tab's content by another tab's: what fades out can hide what
  came in its place. A press finds its target in the last frame, so after typing that moves the
  layout, such as an error appearing below a field, a `frame` comes before the next press.
- `await` waits for all running background work, and its results arrive only with the next `frame`.
  What running work posts with `App.post`, such as a download's progress, also arrives only at
  `await`, so a script cannot show it while the work is held open. Work that a result starts, such
  as the save after the keyring answered, needs another `await` and `frame`. To hold work open, a
  test's fake blocks on a gate it opens between two `Script.run` calls on the same app; an `await`
  in between would wait for the gate.
- The catalog's tests run against `FakeServers`: made-up servers by host, each written as an outline
  of databases, schemas, tables and columns, whose calls a test holds at a gate or fails by their
  key, such as `tables <host>/<database>.<schema>`, and for batched catalog reads of several tables
  in one container `columns <host>/<path> <t1>,<t2>`, `outgoing keys <host>/<path> <t1>,<t2>` and
  `indexes <host>/<path> <t1>,<t2>`. Each connection's calls run one at a time on its
  `Lane`, so a held call also holds the calls behind it on that connection. A held `open` fails as
  timed out once the connect timeout it was given has passed, as a driver's does.
- A script's `type "…"` types one character at a time, as a keyboard does, so the kit's completion
  list opens from a word's second letter, and a `key Enter` after it takes a suggestion. Text that
  must go in as it is, in one edit, is pasted with `clipboard "…"` and `key V control`, as the
  console's tests do through `ConsoleTest.type`. A dot typed opens it at once, and Control+Space
  anywhere. While what the console reads for it is under way, the list stays open on its loading
  row, which keeps it open with nothing to show, and what the read brings shows in the frame after
  the `await` that ends it, without another keystroke; a list with nothing to show and nothing to
  wait for closes. The documentation beside it is made in the background after the tooltip's
  delay, so a script runs `advance 1`, `frame`, `await` and `frame` before it looks. So are quick
  documentation and Control+B, after the hover's delay or the key, and so is what the tree lacks
  for them, read before they answer.
- A data grid tells the rows it built in the frame after the one that built them, so a script runs
  `frame` twice after `scroll`, and only then do the reads of those rows start. `FakeServers` makes
  up a table's rows from their position (`rows`, `values`), whose moments show in Europe/Berlin, as
  the catalog's tests set `State.zone`, whatever the machine's zone; its reads are keyed
  `read <host>/<path> <from>-<to>`, with ` WHERE …` and ` ORDER BY …`, on MongoDB ` FILTER …` and
  ` SORT …`, after them where a filter applies, which `values`, `documents`, `counts` and
  `estimates` also take after the path, refusing a clause or an invalid document as core does, and
  those of a whole value, which `whole` gives,
  `whole <host>/<path> <column> <key>`, and, as core's do, fail as columns changed when the columns
  they are given are not the table's now; `FakeServers.queryFailure` makes core's typed failure.
  Its calls go through core's `Journal` as core's do, a catalog read or a page by its key and a
  console's statement by its text, so that the statement log shows them. A
  test that closes a tab or ends a connection does it before the grid's next frame and the reads in
  flight have settled, as a user can.
- Compare data reads each table whole in its key's order on a read-only link, keyed
  `scan <host>/<path>`, with ` WHERE …` after the path where a condition limits it, whose rows
  `values` gives by that key, sorted as core orders keys, and each portion
  `scan <host>/<path> <from>`; the columns the server makes the values of, which `generated`
  gives, are read keyed `generated <host>/<path>`;
  its writing of the target is keyed `writer <host>/<path>` as it begins, `batch <host>/<path>` for
  each batch and `commit <host>/<path>`, which alone stores what the batches wrote and, as core's
  commit within its bound, ends whatever interrupts it, held or not; a rollback notes
  `rollback <host>/<path>`; a read-only link refuses the writer before anything is sent, `refuses`
  makes a table's batches come back refused, as MyISAM's, and `failsAtGiveUp` with the key of a
  scan fails giving up its rows unread. `SyncTabTest` drives the tab, core's `SyncServerTest` and
  the app's `SyncLanesServerTest` run the comparison, the writing and a saved script against
  `TestServer`, and `MergeTest`, `PairingTest`, `BatchesTest` and `KeyedReadTest` the merge, the
  pairing, the order of the batches and the order of keys without a server.
- A console's statements run against `FakeServers.statement(sql, results, messages…)`, rows made
  with `FakeServers.made` and failures with `serverError`; a statement it does not know fails as
  invalid. Their calls are keyed `run <host> <sql>` for the first portion and
  `next <host> <sql> <from>` for each further one, and a held one that is interrupted ends with a
  cancelled failure, as core's does. A console opens its own connection behind the tree's, so a
  server's `open` key is called twice, and once more on a console's first plain SQL read, on the
  connection that only estimates use, and once more where a table's rows are counted other than at
  its opening, on the connection that only such counts use, and once more where a console's result
  is checked for editability or committed, on the writer connection (`editable <host> <sql>` and
  `write <host>/<path>`, which names a row as core's `Changes` does, by all its values where the
  columns have no key, and opening a table without a primary key reads its indexes, keyed
  `indexes <host>/<path>`), and on PostgreSQL once more where a console is on a database other than
  the tree's first, on the tree's connection to it, which the console opens ahead for its quick
  documentation. Each fake connection keeps a
  transaction and auto-commit as the servers do: `BEGIN`, `COMMIT` and `ROLLBACK` are known
  statements, and on MariaDB and MySQL `SET autocommit=0` or `=1` and `SET completion_type=1`;
  auto-commit off opens a transaction with any other statement, as `begins` does with one; an error fails PostgreSQL's, a failed COMMIT ends
  it there and leaves MariaDB's and MySQL's unless it is of class 40 (`rolledBack`, `deadlock()`),
  which rolls it back, DDL commits theirs, and `rollBackBehind` ends it as a server does by itself;
  a `ROLLBACK TO` a savepoint leaves it open. The server's auto-commit and the driver's idea of it
  are kept apart, as they drift in MySQL Connector/J: `turnsAutoCommitOn` turns the server's on
  behind the driver, also where the statement fails, setting it changes nothing where the driver
  thinks it is so already, and asking for the status sets the driver's from the server's, as core
  does. `cannotReport` makes a host's driver one that cannot read the status, as old MariaDB
  Connector/J. A read left with rows on PostgreSQL in Auto holds a transaction of its own with
  auto-commit off, as core's does, until it is given up, by the link's `giveUp` or `close`;
  `failsAtGiveUp` makes giving up a statement's rows fail, which fails a user's transaction on
  PostgreSQL. `hold(key, n)` lets n calls of the key pass before it holds, as a statement's own
  status before the question after it. A session's closing is background work that `await` waits
  for, so a script that exits runs `SETTLE` before it looks; the keyring fake's `late` holds its
  next call alone, which ignores its interrupt and then does what it was asked, as a native call
  can. `warnsAtGiveUp` gives a give-up a warning. A console's `outcomeWaiting` says that the lane
  has a call's outcome the console has not taken yet, the window in which a test cancels or closes.
  Core's test `Relay` stands between a connection and a real server and `freeze`s it, as a server
  that stops answering. Turning auto-commit on from off under one notes
  `commit by auto-commit <host>`, a change of it `autocommit <host> on` or `off`, and asking for the
  status is keyed `transaction <host>`. The planner's estimate of a console's read runs on that
  connection, keyed `explain <host> <sql>`, with what `plans` gives, on the database `estimatedOn`
  names; `linked` notes every call after the number of the link it ran on, so a test tells the
  console's session from the tree's, `readOnly(link)` tells whether a link was opened read-only,
  and `writes` marks a SQL fragment that a read-only link refuses while a writable link runs it.
- A table's export runs against `FakeServers` as its reads do, keyed `export <host>/<path>`, with the
  rows `values` or `rows` give, written by core's file writers; an import is keyed
  `import <host>/<path>`, each of its batches `import <host>/<path> <n>`, from 1, a cancel of which
  ends it as cancelled, and its commit `import <host>/<path> commit`, which an interrupt does not
  end; a stop or a cancel leaves the rows as last committed, the emptying too, with the file
  read by core and its values read as the columns' kinds say, a NULL for a column that takes none
  refused, and a row that holds a value `refusesImported` names refused as a duplicate key; a read-only link
  refuses it unsent. Core's `TableFilesServerTest` writes every kind of value to files on each
  `TestServer` and reads them back into a table, whole.
- A server monitor's reads run against `FakeServers` too: `sessions`, `variables`, `counters` and
  `locks` give what a host's server has, besides the monitor's own session, numbered as its link;
  the reads are keyed `sessions <host>`, `variables <host>`, `status <host>` and `locks <host>`,
  a cancel `cancel <host> <operation>` and an end `end <host> <id>`.
- The definitions of objects come from one place, the dialect's `DefinitionDialect`
  (`provider.dialect().definitions()`, in core's `definition` package), which lists a schema's or
  database's objects and builds their `Definition`s in one read-only snapshot, for an export
  (`Mode.EXPORT`: without what binds them to the server, each with what it needs) or for a change
  on the server (`Mode.EDIT`: as the server has them, only the objects asked for); the export, a
  view's tab and what copies an object's structure build on it, and what it sends goes through the
  `Sql` its caller makes with the purpose (`Purpose.DEFINITION`, `Purpose.EXPORT`). A view's
  change is a `ViewChange`, whose statements the dialect's `ViewDialect`
  (`provider.dialect().views()`) writes and which are shown before they run.
- A view's tab runs against `FakeServers` too: `%` marks a materialized view in the outline; a
  view's definition reads as `view` gives it, else as a made-up `CREATE VIEW … AS SELECT 1` that
  uses nothing and that nothing uses, keyed `view <host>/<path>` with the path as of `columns`; a
  change runs each statement keyed `ddl <host> <sql>`, adds a created view to the outline and takes
  a dropped one out, is refused unsent on a read-only link, comes to `KeepsColumns` where its first
  statement is one `keepsColumns` names, and a drop without `CASCADE` of a view that `view` says
  something uses comes to `DependedOn` on PostgreSQL; `viewChanges` keeps the changes made. Core's
  `ViewsServerTest` reads, creates, replaces, drops and refreshes views on each `TestServer`.
- A copy of tables runs against `FakeServers` too, on the links' `source()` and `target()`: a
  table's rows are those `rows` or `values` give, read whole as one statement and keyed
  `copy read <host>/<path>`, counted `copy count <host>/<path>`, asked whether it has rows
  `copy has rows <host>/<path>`, emptied `empty <host>/<path>` and written
  `copy write <host>/<path>`; what was emptied and written stays in the transaction until
  `copy commit <host>`, which `rowsOf` then shows, and a rollback, noted `copy rollback <host>`,
  drops it. The target's columns are the outline's, of which none is generated, and it has no
  switch for its checks of foreign keys, as PostgreSQL. A table's
  definition, read `copy define <host>/<path>`, is a made-up `CREATE TABLE <path> (<its outline's
  column lines>)` with a statement each for its index and key; the target runs each statement keyed
  `copy ddl <host> <sql>`, where a `CREATE TABLE` puts the table into the outline, empty, and a
  `DROP TABLE` takes it out, both at once, refused on a read-only link. Rows written one by one, as
  when rows are skipped, are keyed `copy write each <host>/<path>`, which leaves out a row holding a
  value `refusesImported` gives.
- A file run's statements run against `FakeServers` as a console's do, keyed `run <host> <sql>` on
  the run's own link, its transaction's end as the statements `COMMIT` and `ROLLBACK`, and a copy
  notes `copy <host> <sql> <rows>`, failing where `statement` gives its text a failure;
  `failsAtClose(link, failure)` makes a link's closing report a failure, as a session's that the
  notices take. The file is
  chosen by answering the system's dialog in the script, `dialog "<path>"` before the press that
  opens it. Core's `StatementReaderTest` cuts files into windows of every size from one char,
  `FileRunTest` runs them on a made-up session, and `FileRunServerTest` runs hand-written dumps of
  `pg_dump`'s and `mysqldump`'s forms (`core/src/test/resources/sql-files`) on the `TestServer`s,
  whose MySQL lets its user create triggers and routines (`log_bin_trust_function_creators`).
- Routines run against `FakeServers` too: `routine(host, routine, source)` puts a routine and its
  source in its schema or database, read keyed `routines <host>/<path>` and `source <host>/<path>
  <label>`, with the path as of `tables` and the label as `Routine.label` writes it, and `forget`
  takes one out. Each statement of a change is keyed `define <host> <sql>`: a drop that the
  dialect writes takes its routine out, `defines` gives what another does, as a CREATE that puts a
  routine in, and `definitionFails` how it fails; a read-only link refuses the change unsent. A
  statement run with values notes `bind <host> <values>`, NULL for a null, before its `run` key.
  A change runs in the order and with the cancel and restore of core's `Routines.apply`, so that
  its trial, a name of its own (`hooridb_check_…`), is keyed by that name.
  Core's `RoutinesTest` checks what Save, Drop and a call send, and `RoutinesServerTest` lists,
  reads, saves, drops and calls routines on each `TestServer` of SQL.
- A NOT NULL check runs against `FakeServers` too: its tables, listed keyed
  `nullability list <host>/<path>` (with `.<table>` where one is named), are the outline's tables
  with their nullable columns and the estimates `rows` gives, to which `nullabilityDefault`,
  `nullabilityBlockedFk`, `nullabilityIndexed` and `nullabilityStats` add; a table's check, keyed
  `nullability check <host>/<path>`, settles each column as core does, from the rows `values`
  gives. Core's `NullabilityServerTest` checks each `TestServer` of SQL: domains, generated and
  expression-default columns, partitions, `SET NULL` keys, usable and unusable indexes, statistics,
  the probe, the scan, empty tables and the time limit.
- So do Find's: a search of objects, keyed `objects <host>/<path>` with the path of its schema or
  database, finds the outline's tables, views and columns by name, and the routines, triggers and
  views' texts that `defined` gives, a view by its text alone; the tables to search are keyed
  `candidates <host>/<path>`, with the estimates of `rows`, and a table's search
  `search <host>/<path>`, over its rows as `read` makes them up or `values` gives them;
  `failsAtClose` makes closing a host's connection fail. Core's
  `FinderServerTest` searches the servers of SQL in a schema or database of its own, where MariaDB
  and MySQL have root make the trigger, which the binary log asks SUPER for, and the user the
  routine, whose text the server shows its definer alone, and a text with a backslash under
  either escape mode; `DocumentFinderServerTest` searches MongoDB's sample and collections of its
  own on a read-only session, also as a user it makes who may read one collection alone.
- An export runs against `FakeServers` too: it lists the tables and views of the outline, with the
  rows and estimates `rows` gives, and what `objects` adds, as routines and triggers; its calls are
  keyed `export list <host>/<path>` and `export <host>/<database>`, held at its gate before it writes
  a made-up file that names the objects, and `exported` keeps what each export chose;
  `failsAtClose` makes the closing of a host's link, or of one to its database, say that it failed,
  as a monitor's or an export's session's whose last call did not end in time. A script
  answers the file dialog with `dialog "<path>"` before the press that opens it. Core's
  `DumpServerTest` reads real exports back into an empty database of each `TestServer`, statement by
  statement as `Statements.split` splits them, as root on MariaDB and MySQL, and through the
  server's own client in its container (`TestServer.client`: `psql`, `mariadb`, `mysql`), and
  compares what each server's catalog tells of the objects (`pg_catalog`, `information_schema`),
  their definitions and their rows, each value exactly.
- The types of a collection's documents are sampled against `FakeServers` too, from the documents
  `documents` gives: the sample opens keyed `sample <host>/<path>`, reads each batch keyed
  `sample <host>/<path> <from>` and frees its cursor, where Stop leaves it open, keyed
  `sample <host>/<path> close`. Core's `DocumentTypesTest` infers types without a server,
  `CollectionSampleTest` reads batches from a made-up client, and `CollectionSampleServerTest`
  samples MongoDB's `TestServer` on a read-only session.
- A script's windows have no taskbar button, so a test checks what `Taskbar.of` computes for it, as
  a held download of `FakeDrivers` or `FakeUpdater` shows it.
- Updates run against `FakeUpdater`: releases published by version, the helper's result given,
  downloads and restarts recorded, each failable and the download held at its gate `downloading`.
  `State.shown()`, which `main` hands the window's `onShown`, stands for the first frame shown,
  which confirms an update.
- The MCP server is tested in core over a socket on a free port with `java.net.http`
  (`McpServerTest`, both revisions, the HTTP checks, the tools, and the 2026-07-28 skills extension
  manifest, sizes, SHA-256 digests, frontmatter, `-32602` on unknown/outside-manifest URIs and
  absence on 2025-11-25, a stalled request's connection closed within the request time, an answer
  its client does not read losing its slot and connection;
  `TokenStoreTest`;
  `AgentQueryTest`, SQL and MongoDB validation, JSON / Relaxed Extended JSON rendering and limits;
  `AgentQueryServerTest` against each SQL `TestServer` and MongoDB's `TestServer`, refusing writes,
  rolling back SQL session settings, blocking `LOAD DATA LOCAL` at the driver and verifying MongoDB
  read-only `DocumentSession` reads and `Purpose.AGENT` logging; `AgentExecuteTest`, SQL and MongoDB
  write validation and result collection; `AgentExecuteServerTest` against each SQL `TestServer` and
  MongoDB's `TestServer`, verifying SQL manual transactions, commit, rollback, the completed
  MariaDB/MySQL implicit-commit list, and MongoDB immediate writes and `pwd` masking), and in the
  app against `FakeServers` and `FakeDrivers` (`AgentsTest`): both without a socket by handing
  requests to `Agents`'s dispatcher with a clock of the test's (approvals, SQL and MongoDB catalog
  reads, SQL and MongoDB `query` on read-only lanes of its own with read grants, refusals, limits,
  `Purpose.AGENT` logging, action history and read-only grid, rollback failures, timeouts, SQL
  `execute`/`commit`/`rollback` on writable lanes with database pinning, commit statement list
  re-ask, uncertain commit notices, Agents tab Commit/Rollback buttons, Guard questions
  pausing/resuming/rolling back on Exit, server off, Regenerate, Disconnect, delete and lowering
  Agents, MongoDB `execute` cards with `Commands.every` warnings, immediate-effect notes, `pwd`
  masking and `commit`/`rollback` no-transaction errors, rejection, expiry, cancellation and
  revocation) and over a real `McpServer` socket on a free port exercising the posted path and wait
  bound, plus `AgentsMongoServerTest` driving the full app approval flow against MongoDB's real
  `TestServer` in Docker through `Servers.SERVER`.
- MongoDB has no made-up server that runs statements: core's `TestServer` of MongoDB, in Docker with
  the sample of `sample-schema/mongodb.js`, serves core's `DocumentConnectorServerTest`,
  `DocumentSessionServerTest` and `DocumentRunServerTest`, and the app's `DocumentsServerTest`,
  `DocumentConsoleServerTest`, which drive the app through `Servers.SERVER` with the real driver as
  `BudgetTest` does; the statements of the shell are tested without a server by `ScriptTest` and
  `ShellTest`, their colors by `ShellSyntaxTest`, their layout by `LayoutTest`, the console's
  completions and quick documentation by `DocumentConsoleTest` on a made-up MongoDB server of
  `FakeServers`, which knows the catalog alone, Extended JSON by `ExtendedJsonTest`, and the
  summary of explain's replies by `PlanSummaryTest` from replies of MongoDB 4.4, 6.0 and 8.3 kept in
  `core/src/test/resources/explain`, and a router's of a sharded aggregate written after them, as no
  test server is sharded; `DocumentRunServerTest` shows that the server keeps an explain to its own
  time limit alone. Without
  Docker the tests against the real server are skipped; those without one run anyway.
- The app's `ServersServerTest` runs its seam to servers, `Servers.SERVER` on a `Lane`, against
  core's `TestServer`, which comes with core's test-jar; the JDBC drivers for such tests are copied
  by the `jdbc-drivers` execution of the root POM, which a module takes by naming
  `maven-dependency-plugin`. Without Docker these tests are skipped.
- A module's test classes run in `test.forks` JVMs at once (4, `-Dtest.forks=1` for one), in an
  order of chance. Surefire shuffles them by the seed the log names, which
  `-Dsurefire.runOrder.random.seed=` takes, and hands them to the JVMs from one queue as each comes
  free: the seed gives the same order again, but not which classes shared a JVM. Each class's
  report, `target/surefire-reports/TEST-*.xml`, names its JVM in the property `hooridb.test.store`
  and is written as the class ends, so the files' times give each JVM's sequence; with
  `-Dtest.forks=1` and the seed, all of them run in one JVM in that order. Each JVM starts its own
  servers in Docker as its tests ask for them, up to seven: the three of SQL, a second of each with
  the other TLS, and MongoDB. Its own files are the drivers' store, `target/test-driver-store-<n>`,
  and in the app the framework's natives, `target/natives-cache-<n>`; a test's other files are in
  its JUnit temporary folder, and the drivers copied into `target/jdbc-drivers` are only read. A
  test that changes static state puts it back, so that no class depends on another or on its order.
- A test of a give-up that is never answered waits out a bound of one second, core's
  `ShortEnding`, in place of `Execution.ENDING`, and fails where it lasts as long as that;
  `AbandonBoundTest` checks that the app ships `Execution.ENDING` as the bound. So an export's wait
  for a table that another session holds is a second in `DumpServerTest`, not ten.
- Tests open no real windows and need no display, except the opt-in measurement of the performance
  budget below. Tests of `core` need neither the UI framework nor a database that is not started by
  the test itself.

## Performance budget

Speed is what sets HooriDB apart:

1. Start to first frame: under 1 second.
2. Opening a table of 1,000,000 rows on a local server: first rows under 300 ms.
3. Scrolling the grid: no frame over 16 ms.
4. Memory while idle: under 150 MB.

```sh
mvn -pl app -am verify -Dbudget -Dtest=BudgetTest -Dsurefire.failIfNoSpecifiedTests=false
```

`BudgetTest` prints each number beside its budget and asserts no timing; without `-Dbudget` it is
skipped. The start opens real windows and is skipped without a display, the first rows without
Docker.

- Start: HooriDB's `main` as a process of its own in a real window, with the bundle's initial heap
  (`-Xms32m`) and no connections or drivers, a warm-up and then six runs; the first frame as the
  framework logs it, in milliseconds after the process started.
- First rows: from Enter on the table in the tree to the frame that shows its first rows, without a
  window, on each of core's `TestServer`s, five times.
- Scrolling: each `App.frame()` while the wheel scrolls a grid of 1,000,000 made-up rows one step a
  frame at 60 frames a second, with the pointer over the grid. This is the app's share of a frame
  (input, build and layout) without drawing: the framework has no public way yet to drive a real
  window and time its frames.
- Memory: the resident memory (on Windows the working set) of the started process 10 seconds after
  its first frame.

## Releasing

A release is a GitHub release of the tag `vX.Y.Z`, whose commit has the version `X.Y.Z` (SemVer).
Its assets are `HooriDB-X.Y.Z-linux-x64.tar.gz`, `HooriDB-X.Y.Z-windows-x64.zip`,
`HooriDB-X.Y.Z-windows-x64-setup.exe` and `SHA256SUMS`. The archives hold the whole app folder
`HooriDB/`, a jpackage app image with its own runtime, which the helper of
[rethinkj Updater](https://github.com/rethinkj/updater) swaps whole; the Windows installer installs
it for the user alone into `%LOCALAPPDATA%\Programs\HooriDB`, on Linux it is unpacked into a folder
the user may write, such as `~/.local/opt/HooriDB`.

- `mvn -Pbundle verify` builds the bundle of the platform it runs on into `app/target/bundle`; on
  Windows, `ISCC /DVersion=X.Y.Z app/src/bundle/HooriDB.iss` makes the installer from it. The
  workflow `build.yml` does both on Linux and Windows and keeps the results as artifacts; it runs by
  hand on any branch.
- On Linux a start from the app image writes `$XDG_DATA_HOME/applications/dev.hoori.db.desktop` (by
  default `~/.local/share/applications`), which puts HooriDB into the application menu and gives the
  dock its icon, and rewrites it where it points elsewhere, as after a move; an update, which leaves
  the folder in its place, keeps it. To uninstall, delete the app folder and that file; the
  workspace with the connections in `~/.config/hooridb`, the drivers in `~/.local/share/hooridb` and
  the passwords in the system keyring stay until they are deleted too.
- The framework and the updater's helper are SNAPSHOTs, which Central deletes after 90 days. So a
  release pins each `rethinkj-*.version` property of the root `pom.xml` to its timestamped SNAPSHOT,
  as the artifact's `maven-metadata.xml` in Central's snapshot repository names it, such as
  `0.1.0-20261118.121633-120`; the artifacts of one push can differ in it. main keeps plain
  `-SNAPSHOT`.
- To release: on a branch of its own, set the version of the three POMs to `X.Y.Z` and pin the
  properties, check that `mvn -U -Pbundle verify` passes, commit, and push the tag `vX.Y.Z` of that
  commit. The workflow `release.yml` refuses a tag that is not the version and any `-SNAPSHOT` left
  in a POM, builds, and publishes the release. main then gets the next `-SNAPSHOT` version.
- A version with a SemVer pre-release part, such as `X.Y.Z-rc.1`, is a pre-release: `release.yml`
  marks its GitHub release as one, and nightlies and update channels treat it as one too, never
  offering it as stable.
- Nightlies: each night at 06:07 UTC, and by hand, `nightly.yml` builds main when it changed since
  the last nightly as `X.Y.Z-nightly.YYYYMMDDHHMM`, main's version without `-SNAPSHOT` and the UTC
  minute, set for the build alone, and publishes it as a pre-release of the tag
  `vX.Y.Z-nightly.YYYYMMDDHHMM` with the same assets, never marked Latest, which stays on the stable
  release; it keeps the 14 newest nightlies and deletes older ones with their tags. It fails while a
  stable release has main's X.Y.Z or a higher one, as after a release before main got its next
  version. `release.yml` ignores nightly tags.

## Changes

- Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/):
  `<type>(<scope>): <summary>`, for example `feat(app): add the connection dialog`. The scope is the
  module when the change stays in one. Keep them short: a subject of at most 72 characters, and a
  body only when the diff does not show why.
- Java code is formatted by Palantir Java Format in its Google style (two spaces, 100 columns, one
  call of a chain per line), through Spotless, as the UI framework's is. `mvn verify` fails on a
  file that is not formatted; format before committing and do not break lines by hand against it.
- No files that describe your own work: no plans, summaries, reports or review notes. What changed
  and why goes in the commit message. Plans and status are not kept in the repository.
- Keep out of commits: secrets, tokens and connection strings with credentials; home folder and temp
  paths and machine names; names of people attached to their plans or opinions; links and numbers of
  a private issue tracker.
