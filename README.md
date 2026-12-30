# TinyDB

TinyDB is a Java learning project for building a page-based database engine. It uses a single database file and a companion write-ahead log (WAL).

## Project status

TinyDB has checksummed 4096-byte pages, a pager and free list, and a buffer pool with pinning and eviction. The B+ tree supports exact lookup, stable-root insertion, range scans, and deletion with page reuse. Its tests include 100,000 seeded operations checked against `TreeMap`.

The page transaction API supports committing and rolling back replacements of existing pages, recovery on open, and explicit checkpoints. Readers can overlap, and writes take an exclusive transaction lock with a configurable acquisition timeout. B+ tree mutations still write directly through the pager. Transactional page allocation is future work.

The crash harness checks recovery of two-page commits in an existing B+ tree. It covers 2,400 seeded trials, 160 single-crash boundary cases, and 28 cases with a second crash during recovery. The full local suite passed 124 tests.

See [PROGRESS.md](PROGRESS.md) for verification and the roadmap, and [FILE_FORMAT.md](docs/FILE_FORMAT.md) for the page and WAL layouts.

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
