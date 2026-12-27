# TinyDB Progress

- **Current phase** — Phase 2 closeout
- **Working branch** — `phase-1-storage`
- **Next milestone** — Phase 3 write-ahead log and transactions

## Verification log

| Evidence | Result |
| --- | --- |
| Windows toolchain | Eclipse Temurin JDK and `javac` 21.0.13.1. Apache Maven 3.10.3 running on the same JDK. |
| Phase 1 | GitHub Actions passed for buffer-pool commit `5442f9e`. The local build reported 45 passing tests. |
| Phase 2 local reports | 82 passing tests, including six each for tree insertion, range scans, and deletion. |
| Phase 2 randomized verification | A passing run of 100,000 operations against `TreeMap` was reported. The validator and randomized test source were absent from this checkout at closeout, so the run cannot be reproduced from this snapshot. |
| [GitHub Actions](https://github.com/Shaurya-XD/tiny-db/actions/workflows/ci.yml) | Check the workflow for verification of the Phase 2 commits. |

## Phase 0 — Setup

- [x] Install JDK 21+ and Maven. Set up the Maven project with JUnit 5, SpotBugs, Spotless, and JaCoCo.
- [x] Create the GitHub repository and phase branch. Run `mvn verify` in GitHub Actions.
- [x] Add `README.md`, `PROGRESS.md`, and an ADR template.
- [x] Define the exception hierarchy and a `Config` record with all limits.

**Done when** — The complete Phase 0 changes pass `mvn verify` locally and in GitHub Actions.

## Phase 1 — I/O, pages, and buffer pool

- [x] Define `FileIO` and implement `FileChannelIO` with positional read/write loops, sync, size, and close.
- [x] Add a minimal in-memory `SimulatedDisk` for tests.
- [x] Define the CRC32C page format and header page. Implement the free list and `Pager`.
- [x] Implement `BufferPool` and `PageRef` with pin counts, dirty flags, and a handwritten LRU list.

**Done when** — Read, write, eviction, and pinning tests pass. A flipped bit is detected as corruption. No pins leak.

## Phase 2 — B+ tree

- [x] Add order-preserving key encoding and a comparator. Build a slotted-page helper that validates offsets.
- [x] Implement leaf and internal nodes, `find`, insertion with splits, and root splitting in place.
- [x] Add range scans and deletion. Free empty pages without merging underfull pages.
- [ ] Implement `validate()` and compare randomized operations against `TreeMap`.

**Done when** — At least 100,000 randomized operations match the reference model, and `validate()` passes after every batch.

## Phase 3 — WAL and transactions

- [ ] Define the WAL header and frame format. Implement the writer and in-memory WAL index.
- [ ] Implement the buffer pool → WAL → database read path, commit, and rollback.
- [ ] Implement recovery on open, checkpointing, and the file lock.
- [ ] Define transaction states and implement the reader-writer lock policy and timeouts.

**Done when** — Restart replays committed work, truncated WAL frames and bad checksums are handled, and lock timeouts work.

## Phase 4 — Crash harness

- [ ] Extend `SimulatedDisk` with durable and pending writes, torn writes, and crash injection at selected writes or syncs.
- [ ] Run randomized workloads against a reference model and check recovered state after each simulated crash.

**Done when** — Thousands of crash-injection iterations pass and any discovered bugs have regression coverage.

Finish the crash-tested B+ tree storage milestone before starting SQL.

## Phase 5 — SQL front end

- [ ] Build the lexer, recursive-descent parser, and AST.
- [ ] Implement the catalog tree, binder, and type checks.
- [ ] Execute `CREATE TABLE`, `DROP TABLE`, `INSERT`, `SELECT`, `UPDATE`, `DELETE`, and transaction commands.

**Done when** — A basic SQL session works end to end in the shell.

## Phase 6 — Indexes and planner

- [ ] Implement `CREATE INDEX` and maintain indexes on insertion, update, and deletion.
- [ ] Add the rule-based planner, operator factory, and `EXPLAIN`.

**Done when** — The index-versus-scan benchmark shows the planner's effect.

## Phase 7 — Server and shell

- [ ] Implement the protocol codec, `ServerSocket`, bounded thread pool, timeouts, and limits.
- [ ] Add idle-transaction rollback, a shutdown hook, and optional password support.
- [ ] Add the shell client and its interactive loop.

**Done when** — Tests for malformed frames, oversized frames, and slow clients pass.

## Phase 8 — Hardening and proof

- [ ] Run differential tests against SQLite, add fuzz targets, and clean up static-analysis findings.
- [ ] Run JMH benchmarks and record the environment and measured results in `BENCHMARKS.md`.
- [ ] Finish the architecture, file format, protocol, ADR, and README documentation.
- [ ] Add the Dockerfile and cut a release tag.

**Done when** — The documentation is complete and the reported results have been measured and recorded.
