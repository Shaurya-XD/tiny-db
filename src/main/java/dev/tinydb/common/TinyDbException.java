package dev.tinydb.common;

import java.io.Serial;

/** Base type for failures reported by TinyDB. */
public abstract class TinyDbException extends RuntimeException {

  @Serial private static final long serialVersionUID = 1L;

  protected TinyDbException(String message) {
    super(message);
  }

  protected TinyDbException(String message, Throwable cause) {
    super(message, cause);
  }
}
