package dev.tinydb.common;

import java.io.Serial;

/** Reports stored bytes that violate the database or WAL format. */
public final class CorruptionException extends StorageException {

  @Serial private static final long serialVersionUID = 1L;

  public CorruptionException(String message) {
    super(message);
  }
}
