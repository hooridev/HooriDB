# HooriDB

A desktop database manager in Java: `core` (connections, metadata, queries; no UI) and `app` (the
desktop app, drawn with rethinkj UI). JDK 25 and Maven 3.9, no wrapper.

- `mvn verify` builds and tests; `mvn spotless:apply` formats, and verify fails without it.
- Commit messages follow Conventional Commits.
