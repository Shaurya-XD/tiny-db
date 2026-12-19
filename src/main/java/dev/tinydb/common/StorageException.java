package dev.tinydb.common;

import java.io.Serial;

/** Reports a database file or write-ahead log operation that failed. */
public class StorageException extends TinyDbException {

  @Serial private static final long serialVersionUID = 1L;

  public StorageException(String message) {
    super(message);
  }

  /** Preserves the underlying failure for diagnostics. */
  public StorageException(String message, Throwable cause) {
    super(message, cause);
  }
}
