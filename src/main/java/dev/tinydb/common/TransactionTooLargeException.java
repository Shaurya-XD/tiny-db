package dev.tinydb.common;

import java.io.Serial;

/** Reports that a transaction's dirty pages cannot fit in the buffer pool. */
public final class TransactionTooLargeException extends TinyDbException {

  @Serial private static final long serialVersionUID = 1L;

  public TransactionTooLargeException(String message) {
    super(message);
  }
}
