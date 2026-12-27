package dev.tinydb.common;

import java.util.Objects;

/** Immutable resource limits and durability settings for a TinyDB instance. */
public record Config(
    int bufferPoolPages,
    int maxKeyBytes,
    int maxCellBytes,
    int walCheckpointFrames,
    int lockTimeoutMillis,
    int transactionIdleTimeoutMillis,
    int maxStatementBytes,
    int maxExpressionDepth,
    int maxIdentifierBytes,
    int maxSortRows,
    int maxConnections,
    int socketReadTimeoutMillis,
    int statementTimeoutMillis,
    int maxRequestBytes,
    int maxResultRows,
    int maxResultBytes,
    Synchronous synchronous) {

  // Four cells at this ceiling leave 256 bytes on a v1 page for page metadata.
  private static final int MAX_V1_CELL_BYTES = 960;

  /** Controls whether commits and checkpoints request durable storage. */
  public enum Synchronous {
    FULL,
    // Reserved for benchmarks that intentionally disable durability.
    OFF
  }

  /** Validates limits before a database can use them. */
  public Config {
    requirePositive("bufferPoolPages", bufferPoolPages);
    requirePositive("maxKeyBytes", maxKeyBytes);
    requirePositive("maxCellBytes", maxCellBytes);
    requirePositive("walCheckpointFrames", walCheckpointFrames);
    requirePositive("lockTimeoutMillis", lockTimeoutMillis);
    requirePositive("transactionIdleTimeoutMillis", transactionIdleTimeoutMillis);
    requirePositive("maxStatementBytes", maxStatementBytes);
    requirePositive("maxExpressionDepth", maxExpressionDepth);
    requirePositive("maxIdentifierBytes", maxIdentifierBytes);
    requirePositive("maxSortRows", maxSortRows);
    requirePositive("maxConnections", maxConnections);
    requirePositive("socketReadTimeoutMillis", socketReadTimeoutMillis);
    requirePositive("statementTimeoutMillis", statementTimeoutMillis);
    requirePositive("maxRequestBytes", maxRequestBytes);
    requirePositive("maxResultRows", maxResultRows);
    requirePositive("maxResultBytes", maxResultBytes);

    if (maxCellBytes > MAX_V1_CELL_BYTES) {
      throw new IllegalArgumentException("maxCellBytes must be at most " + MAX_V1_CELL_BYTES);
    }
    if (maxKeyBytes >= maxCellBytes) {
      throw new IllegalArgumentException("maxKeyBytes must be smaller than maxCellBytes");
    }

    Objects.requireNonNull(synchronous, "synchronous");
  }

  /** Returns the default configuration with durable commits enabled. */
  public static Config defaults() {
    return new Config(
        /* bufferPoolPages= */ 1_024,
        /* maxKeyBytes= */ 256,
        /* maxCellBytes= */ MAX_V1_CELL_BYTES,
        /* walCheckpointFrames= */ 1_000,
        /* lockTimeoutMillis= */ 5_000,
        /* transactionIdleTimeoutMillis= */ 10_000,
        /* maxStatementBytes= */ 64 * 1_024,
        /* maxExpressionDepth= */ 64,
        /* maxIdentifierBytes= */ 128,
        /* maxSortRows= */ 10_000,
        /* maxConnections= */ 32,
        /* socketReadTimeoutMillis= */ 30_000,
        /* statementTimeoutMillis= */ 5_000,
        /* maxRequestBytes= */ 1_024 * 1_024,
        /* maxResultRows= */ 10_000,
        /* maxResultBytes= */ 4 * 1_024 * 1_024,
        Synchronous.FULL);
  }

  private static void requirePositive(String name, int value) {
    if (value <= 0) {
      throw new IllegalArgumentException(name + " must be positive");
    }
  }
}
