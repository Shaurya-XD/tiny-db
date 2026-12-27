package dev.tinydb.common;

import static org.junit.jupiter.api.Assertions.assertSame;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class StorageExceptionTest {

  @Test
  void preservesOriginalIoFailure() {
    IOException cause = new IOException("Read failed");
    StorageException failure = new StorageException("Could not read database page", cause);

    // Diagnostics should be able to inspect the exact original exception.
    assertSame(cause, failure.getCause());
  }
}
