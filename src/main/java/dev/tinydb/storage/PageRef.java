package dev.tinydb.storage;

/** A handle that keeps one buffer-pool frame pinned until closed. */
public final class PageRef implements AutoCloseable {

  private final BufferPool pool;
  private final BufferPool.Frame frame;
  private boolean closed;

  PageRef(BufferPool pool, BufferPool.Frame frame) {
    this.pool = pool;
    this.frame = frame;
  }

  /** Returns the number of the pinned page. */
  public long pageNumber() {
    checkOpen();
    return frame.pageNumber;
  }

  /** Returns the current immutable page image. */
  public Page page() {
    checkOpen();
    return frame.page;
  }

  /** Installs a new page image in memory and marks the frame dirty. */
  public void replace(Page page) {
    checkOpen();
    pool.replace(frame, page);
  }

  /** Releases this handle's pin. Repeated closes have no effect. */
  @Override
  public void close() {
    if (!closed) {
      closed = true;
      pool.unpin(frame);
    }
  }

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("Page reference is closed");
    }
  }
}
