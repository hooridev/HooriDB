# HooriDB

A desktop database manager (PostgreSQL, MariaDB, MySQL, MongoDB) in Java, drawn with
[rethinkj UI](https://ui.rethinkj.com), whose first real app it is. This file routes; it does not
describe features. What a feature does is owned by its code and tests: read them.

## Build

- JDK 25 and Maven 3.9+, no wrapper. Desktop only: Windows 11+ and Linux, x64.
- `mvn verify` builds and tests all; `mvn spotless:apply` formats (Palantir, Google style), and
  verify fails on an unformatted file; `mvn -q -pl app -am compile exec:exec` starts the app.
- The framework is a set of SNAPSHOTs (`rethinkj-*.version` in the root POM) that change with
  each of its pushes; `mvn -U` fetches the newest, and a build that broke overnight may need a small
  change for its API. Docs for agents: https://ui.rethinkj.com/llms.txt; read a component's page
  before using it.
- `-Dargs="--script <file> --out <folder>"` runs a script instead of a window, in a new temporary
  config folder (or `--config <folder>`), without keyring or drivers.
- `-Dhooridb.releases=<url>` points the app image's updater at a GitHub-compatible API, to try an
  update between two local bundles. Releases: the header of `.github/workflows/release.yml`.

## Checks that fail the build or CI

- `SourceRulesTest` (core and app): SonarCloud's most broken rules (S3776, S3358, S1192, S112, ...)
  and ours (providers named only in dialects, JDBC statements only where `Journal` is named, the
  MongoDB driver only in its bridge, American English). Its `source-rules-baseline.txt` only
  shrinks: fix a finding, never list it. SonarCloud stays the gate on each pull request.
- `.github/repo-policy.sh` in CI: no plan, note, report or archive folders, no Markdown beyond
  this file, `README.md`, the website's pages and the MCP skill, no screenshots outside
  `docs/public`. Git history is the archive; what changed and why goes in the commit message.

## Code

- `core` has no UI; `app` depends on `core`. What can be tested without a view belongs in core.
- Data are records; `State` is a plain mutable class whose handlers replace records. Views are
  functions of the state, rebuilt after each input: no listeners or observables.
- Database, file and network work never runs on the app's thread: `app.background(...)` with
  values only in its closure (never the state or elements), its result back via a posted task;
  the view shows that it waits, and closing what asked cancels it.
- Views read `Theme.CURRENT.get()` once at their top; handlers and background work read
  `state.theme`. Only the theme's tokens for color, size and font; `HooriDb.COLOR` is the icon's.
- Typed values: enums and records in choices, the kit's `Format` in fields and grid columns,
  `Editing` with a `Part` per field for a form (see `ConnectionDialog`).
- What a provider does its own way lives in its dialect, `provider.dialect()` (SQL),
  `provider.documents()` (MongoDB) or `provider.traits()`; logic asks for a trait named for the
  behavior. The app picks `Language.of(provider)` once (`Sql` or `Shell`).
- Every statement and command goes through `dev.hoori.db.core.log.Journal` with its `Purpose`,
  which masks passwords. Read-only connections are made so in `Connector.open` and checked by
  `ReadWrite`; MongoDB's by `DocumentSession.command` with `Commands.reads`. A new send path keeps
  both.
- The shell's syntax is lexed once, by core's `document.Lexer`; SQL is split by `sql.Statements`.
  Reuse them.
- Credentials never go into logs, exception messages, element trees or stored images.
- Where the framework lacks something or does it wrong, report it to rethinkj/ui with the smallest
  case instead of building around it, unless only a database tool would need it: then build it
  here from the kit's parts, and ask upstream only for the hook.

## Tests

- No real windows or display. Tests protect domain logic, not clicks or layout.
- Script tests (`Script.run(text, app, folder)`, steps in the framework's "Testing and agents"
  docs) select by role and label, so every control has a label. Traps: after a dialog or menu
  opens or closes, or a part of a view is replaced, run `advance 1` and `frame` (fades hide it);
  `await` waits for background work, whose results show only at the next `frame`; `type` types one
  character at a time (completion opens), so paste exact text with `clipboard "…"` and
  `key V control`; a grid tells its rows in the frame after, so `frame` twice after `scroll`.
- Fakes: `FakeServers` (catalog, rows, consoles, every tool's calls by key, held at gates; its
  javadoc names the keys), `FakeDrivers`, `FakeUpdater`. Hold work open with a gate opened between
  two `Script.run` calls on one app.
- Real servers: core's `TestServer` in Docker; without Docker those tests skip. MongoDB has only
  the real one.
- Test classes run in 4 JVMs in random order (`-Dtest.forks=1`, `-Dsurefire.runOrder.random.seed=`
  to repeat). A test that changes static state puts it back.
- A give-up that is never answered waits out core's `ShortEnding` (1 s), not `Execution.ENDING`.
- Speed sets HooriDB apart: `BudgetTest` (`-Dbudget`) measures start, first rows, scrolling and
  idle memory against their budgets.

## Commits

- Conventional Commits, subject at most 72 characters, scope the module; a body only where the
  diff does not show why.
- Keep out of commits: secrets and connection strings with credentials, home or temp paths,
  machine names, people's names attached to plans or opinions, private tracker links or numbers.
- Code, comments and docs in American English; "Cancelled" stays as Java writes it.
