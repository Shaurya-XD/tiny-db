# TinyDB Progress

- **Current phase** — Phase 4 closeout
- **Working branch** — `phase-4-crash-harness`
- **Next milestone** — Phase 5 SQL front end

## Verification log

| Evidence | Result |
| --- | --- |
| Windows toolchain | Eclipse Temurin JDK and `javac` 21.0.13.1. Apache Maven 3.10.3 running on the same JDK. |
| Phase 1 | GitHub Actions passed for buffer-pool commit `5442f9e`. The local build reported 45 passing tests. |
| [Phase 2 CI](https://github.com/Shaurya-XD/tiny-db/actions/runs/52119758060) | 95 passing tests, including the restored validator and 100,000 seeded operations against `TreeMap`. |
| Phase 3 local verification | 119 passing tests with zero failures, errors, or skips. Coverage includes WAL replay, rollback, checkpoints, and transaction lock timeouts. |
| Phase 4 local verification | 124 passing tests with zero failures, errors, or skips. Crash recovery passed 2,400 seeded trials (`0x7D34A21B`), 160 single-crash boundary cases, and 28 double-crash recovery cases, plus two disk behavior tests. |
| [GitHub Actions](https://github.com/Shaurya-XD/tiny-db/actions/workflows/ci.yml) | Branch verification runs. |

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
- [x] Implement `validate()` and compare randomized operations against `TreeMap`.

**Done when** — At least 100,000 randomized operations match the reference model, and `validate()` passes after every batch.

## Phase 3 — WAL and transactions

- [x] Define the WAL header and frame format. Implement the writer and in-memory WAL index.
- [x] Implement the buffer pool → WAL → database read path, commit, and rollback for existing data pages.
- [x] Implement recovery on open, explicit checkpointing, and the file lock.
- [x] Define transaction states and implement the reader-writer lock policy and acquisition timeouts.

**Done when** — Restart replays committed work, truncated WAL frames and bad checksums are handled, and lock timeouts work.

## Phase 4 — Crash harness

- [x] Add a test-only `CrashDisk` with durable and pending writes, torn writes, and crash injection after selected writes, truncates, and syncs.
- [x] Compare recovered two-page updates against a `TreeMap` reference and validate the B+ tree after recovery. Exercise a second crash during replay.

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
