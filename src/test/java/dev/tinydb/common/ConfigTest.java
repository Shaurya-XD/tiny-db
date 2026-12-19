package dev.tinydb.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ConfigTest {

  @Test
  void defaultsEnableDurability() {
    assertEquals(Config.Synchronous.FULL, Config.defaults().synchronous());
  }

  @Test
  void rejectsZeroCellSize() {
    assertThrows(IllegalArgumentException.class, () -> withCellLimit(0));
  }

  @Test
  void rejectsCellSizeAbovePageBudget() {
    assertThrows(IllegalArgumentException.class, () -> withCellLimit(961));
  }

  private static Config withCellLimit(int maxCellBytes) {
    // Isolate the setting under test by keeping every other value at its default.
    Config defaults = Config.defaults();
    return new Config(
        defaults.bufferPoolPages(),
        defaults.maxKeyBytes(),
        maxCellBytes,
        defaults.walCheckpointFrames(),
        defaults.lockTimeoutMillis(),
        defaults.transactionIdleTimeoutMillis(),
        defaults.maxStatementBytes(),
        defaults.maxExpressionDepth(),
        defaults.maxIdentifierBytes(),
        defaults.maxSortRows(),
        defaults.maxConnections(),
        defaults.socketReadTimeoutMillis(),
        defaults.statementTimeoutMillis(),
        defaults.maxRequestBytes(),
        defaults.maxResultRows(),
        defaults.maxResultBytes(),
        defaults.synchronous());
  }
}
