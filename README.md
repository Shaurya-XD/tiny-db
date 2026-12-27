# TinyDB

TinyDB is a Java learning project to build a single-file, page-based database engine. The planned engine uses a B+ tree for storage and a write-ahead log for atomic commits and crash recovery.

## Project status

TinyDB currently has a file-backed storage layer with checksummed 4096-byte pages, a pager and free list, and a buffer pool with pinning and eviction. The B+ tree supports exact lookup, insertion with a stable root page number, ordered range scans, and deletion that returns empty pages to the free list. Tree mutations currently write through the pager. Phase 3 adds the write-ahead log, recovery, and transactions.

See [PROGRESS.md](PROGRESS.md) for the roadmap, completed work, and verification evidence.

## Build and test

You need JDK 21 or newer and Apache Maven. The build targets Java 21. From the repository root, run:

```sh
mvn verify
```

The build runs the JUnit 5 suite, checks Java formatting with Spotless, runs SpotBugs, and generates a JaCoCo coverage report. GitHub Actions runs the same build on Ubuntu with Temurin JDK 21.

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
