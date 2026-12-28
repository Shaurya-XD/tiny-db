package dev.tinydb.txn;

import dev.tinydb.common.Config;
import dev.tinydb.common.DatabaseBusyException;
import dev.tinydb.common.StorageException;
import dev.tinydb.storage.DatabaseStorage;
import dev.tinydb.storage.Page;
import dev.tinydb.storage.PageRef;
import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Owns a storage session and coordinates transactions within the JVM. */
public final class TransactionManager implements Closeable {

  public enum State {
    ACTIVE,
    COMMITTED,
    ROLLED_BACK,
    FAILED
  }

  private enum Mode {
    READ,
    WRITE
  }

  private final DatabaseStorage storage;
  private final int lockTimeoutMillis;
  private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock(true);

  // Read transactions can overlap, but their buffer-pool operations must be serialized.
  private final Object readCacheAccess = new Object();

  private volatile boolean closed;
  private volatile boolean failed;

  private TransactionManager(DatabaseStorage storage, int lockTimeoutMillis) {
    this.storage = storage;
    this.lockTimeoutMillis = lockTimeoutMillis;
  }

  /** Opens and recovers the database before admitting transactions. */
  public static TransactionManager open(Path path, Config config) throws IOException {
    return new TransactionManager(DatabaseStorage.open(path, config), config.lockTimeoutMillis());
  }

  /** Begins a read-only transaction on the calling thread. */
  public Transaction beginRead() {
    return begin(Mode.READ, gate.readLock());
  }

  /** Begins an exclusive write transaction on the calling thread. */
  public Transaction beginWrite() {
    return begin(Mode.WRITE, gate.writeLock());
  }

  /** Checkpoints between transactions while holding the exclusive lock. */
  public void checkpoint() {
    Lock lock = gate.writeLock();
    acquire(lock);
    try {
      checkUsable();
      try {
        storage.checkpoint();
      } catch (StorageException e) {
        failed = true;
        throw e;
      }
    } finally {
      lock.unlock();
    }
  }

  /** Waits for active transactions to finish, then closes the storage session. */
  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }

    Lock lock = gate.writeLock();
    acquire(lock);
    try {
      if (!closed) {
        try {
          storage.close();
        } finally {
          closed = true;
        }
      }
    } finally {
      lock.unlock();
    }
  }

  private Transaction begin(Mode mode, Lock lock) {
    acquire(lock);
    try {
      checkUsable();
      return new Transaction(mode, lock);
    } catch (RuntimeException | Error e) {
      lock.unlock();
      throw e;
    }
  }

  private void acquire(Lock lock) {
    // In particular, a thread holding a read lock cannot upgrade it to a write lock.
    if (gate.getReadHoldCount() != 0 || gate.isWriteLockedByCurrentThread()) {
      throw new IllegalStateException("Finish the current transaction first");
    }

    try {
      if (!lock.tryLock(lockTimeoutMillis, TimeUnit.MILLISECONDS)) {
        throw new DatabaseBusyException(
            "Timed out after " + lockTimeoutMillis + " ms waiting for the transaction lock");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new DatabaseBusyException("Interrupted while waiting for the transaction lock");
    }
  }

  private void checkUsable() {
    if (closed) {
      throw new IllegalStateException("Transaction manager is closed");
    }
    if (failed) {
      throw new StorageException("Close and reopen the database after a failed storage operation");
    }
  }

  /** A transaction handle owned by the thread that began it. */
  public final class Transaction implements AutoCloseable {

    private final Mode mode;
    private final Lock lock;
    private final Thread owner = Thread.currentThread();

    private State state = State.ACTIVE;

    private Transaction(Mode mode, Lock lock) {
      this.mode = mode;
      this.lock = lock;
    }

    public State state() {
      checkOwner();
      return state;
    }

    /** Reads an immutable page snapshot and releases the buffer-pool pin. */
    public Page readPage(long pageNumber) {
      checkActive();
      synchronized (readCacheAccess) {
        try (PageRef ref = storage.pin(pageNumber)) {
          return ref.page();
        }
      }
    }

    /** Replaces an existing page in the current write set. */
    public void replacePage(long pageNumber, Page page) {
      checkActive();
      if (mode != Mode.WRITE) {
        throw new IllegalStateException("Page replacement requires a write transaction");
      }

      // The exclusive transaction lock gives this writer sole access to storage.
      try (PageRef ref = storage.pin(pageNumber)) {
        ref.replace(page);
      }
    }

    /** Commits changes for a writer and ends the transaction. */
    public void commit() {
      finish(true);
    }

    /** Discards changes for a writer and ends the transaction. */
    public void rollback() {
      finish(false);
    }

    /** Rolls back an active transaction when its scope exits. */
    @Override
    public void close() {
      checkOwner();
      if (state == State.ACTIVE) {
        rollback();
      }
    }

    private void finish(boolean commit) {
      checkActive();
      try {
        if (mode == Mode.WRITE) {
          if (commit) {
            storage.commit();
          } else {
            storage.rollback();
          }
        }
        state = commit ? State.COMMITTED : State.ROLLED_BACK;
      } catch (RuntimeException | Error e) {
        // A failed commit can have an uncertain outcome. Recovery resolves it on reopen.
        state = State.FAILED;
        failed = true;
        throw e;
      } finally {
        lock.unlock();
      }
    }

    private void checkActive() {
      checkOwner();
      if (state != State.ACTIVE) {
        throw new IllegalStateException("Transaction is " + state);
      }
    }

    private void checkOwner() {
      if (Thread.currentThread() != owner) {
        throw new IllegalStateException("Transaction must be used by the thread that began it");
      }
    }
  }
}
