# HooriDB

A desktop database manager in Java: `core` (connections, metadata, queries; no UI) and `app` (the
desktop app, drawn with rethinkj UI). JDK 25 and Maven 3.9, no wrapper.

- `mvn verify` builds and tests; `mvn spotless:apply` formats, and verify fails without it.
- For [focused tests](README.md#focused-tests), format edits and run the test in one Maven process.
- Commit messages follow Conventional Commits.
