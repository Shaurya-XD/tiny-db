package dev.tinydb.common;

import java.io.Serial;

/** Reports that a required database lock could not be acquired. */
public final class DatabaseBusyException extends TinyDbException {

  @Serial private static final long serialVersionUID = 1L;

  public DatabaseBusyException(String message) {
    super(message);
  }
}
