package dev.tinydb.crash;

/** Signals that the simulated machine lost power. */
public final class SimulatedCrashException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public SimulatedCrashException(String message) {
    super(message);
  }
}
