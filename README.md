# TinyDB

TinyDB is a Java learning project to build a single-file, page-based database engine. The planned engine uses a B+ tree for storage and a write-ahead log for atomic commits and crash recovery.

## Project status

Phase 0 is in progress. The Maven build runs a JUnit 5 smoke test, checks Java formatting with Spotless, runs SpotBugs, and configures JaCoCo coverage reporting. GitHub Actions runs the build on Ubuntu with Temurin JDK 21.

See [PROGRESS.md](PROGRESS.md) for the roadmap, completed work, and verification evidence.

## Build and test

You need JDK 21 or newer and Apache Maven. The build targets Java 21. From the repository root, run:

```sh
mvn verify
```

The command runs the tests and build checks. At the current stage, expect one passing smoke test and `BUILD SUCCESS`.

## Planned scope

- A single database file and one write-ahead log file
- Fixed-size pages, a buffer pool, and B+ trees for tables and indexes
- Commit, rollback, checkpointing, and crash recovery
- A small SQL subset with `INTEGER` and `TEXT`, single-column primary keys, secondary indexes, and `EXPLAIN`
- An embedded Java API, a command-line shell, and a TCP server
- Crash-injection tests, differential tests against SQLite, and measured benchmarks

The first version leaves joins, subqueries, `GROUP BY`, `NULL`, multi-column indexes, MVCC, replication, TLS, and concurrent writers out of scope.

## Design decisions

Architecture decision records live in [`docs/adr/`](docs/adr/). Each record describes the problem, the options considered, the decision, and its consequences.