package dev.tinydb.common;

import java.io.Serial;

/** Reports a SQL syntax error or a statement that violates a SQL rule. */
public final class SqlException extends TinyDbException {

  @Serial private static final long serialVersionUID = 1L;

  public SqlException(String message) {
    super(message);
  }
}
