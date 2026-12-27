package dev.tinydb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.tinydb.common.CorruptionException;
import dev.tinydb.common.TransactionTooLargeException;
import dev.tinydb.crash.SimulatedDisk;
import dev.tinydb.io.FileIO;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class BufferPoolTest {

  @Test
  void keepsAFramePinnedUntilTheLastHandleCloses() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long first = pager.allocatePage(dataPage(10));
      long second = pager.allocatePage(dataPage(20));
      BufferPool pool = BufferPool.create(pager, 1);

      try (PageRef outer = pool.pin(first)) {
        try (PageRef inner = pool.pin(first)) {
          assertEquals(first, inner.pageNumber());
          assertSame(outer.page(), inner.page());
          assertThrows(IllegalStateException.class, pool::assertNoPins);
        }

        // Closing one handle leaves the other handle's pin in place.
        assertThrows(IllegalStateException.class, () -> pool.pin(second));
      }

      assertEquals(20, snapshot(pool, second).payload().getInt());
      pool.assertNoPins();
    }
  }

  @Test
  void evictsTheLeastRecentlyReleasedCleanPage() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long first = pager.allocatePage(dataPage(10));
      long second = pager.allocatePage(dataPage(20));
      long third = pager.allocatePage(dataPage(30));
      BufferPool pool = BufferPool.create(pager, 2);

      Page firstImage = snapshot(pool, first);
      Page secondImage = snapshot(pool, second);
      assertSame(firstImage, snapshot(pool, first));

      // Loading a third page evicts the second, which was released least recently.
      snapshot(pool, third);

      assertSame(firstImage, snapshot(pool, first));
      assertNotSame(secondImage, snapshot(pool, second));
      pool.assertNoPins();
    }
  }

  @Test
  void rejectsUseAfterCloseAndAllowsRepeatedClose() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long pageNumber = pager.allocatePage(dataPage(10));
      BufferPool pool = BufferPool.create(pager, 1);

      PageRef ref = pool.pin(pageNumber);
      ref.close();
      ref.close();

      assertThrows(IllegalStateException.class, ref::pageNumber);
      assertThrows(IllegalStateException.class, ref::page);
      assertThrows(IllegalStateException.class, () -> ref.replace(dataPage(20)));
      assertEquals(10, snapshot(pool, pageNumber).payload().getInt());
      pool.assertNoPins();
    }
  }

  @Test
  void dirtyPageStaysInMemoryUntilDiscarded() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long first = pager.allocatePage(dataPage(10));
      long second = pager.allocatePage(dataPage(20));
      BufferPool pool = BufferPool.create(pager, 1);

      try (PageRef ref = pool.pin(first)) {
        ref.replace(dataPage(99));
      }

      assertEquals(99, snapshot(pool, first).payload().getInt());
      assertEquals(10, pager.readPage(first).payload().getInt());
      assertThrows(TransactionTooLargeException.class, () -> pool.pin(second));

      pool.discardDirtyPages();

      assertEquals(10, snapshot(pool, first).payload().getInt());
      assertEquals(20, snapshot(pool, second).payload().getInt());
      pool.assertNoPins();
    }
  }

  @Test
  void evictsACleanFrameWhileKeepingTheDirtyFrame() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long first = pager.allocatePage(dataPage(10));
      long second = pager.allocatePage(dataPage(20));
      long third = pager.allocatePage(dataPage(30));
      BufferPool pool = BufferPool.create(pager, 2);

      Page replacement = dataPage(99);
      try (PageRef ref = pool.pin(first)) {
        ref.replace(replacement);
      }
      Page secondImage = snapshot(pool, second);

      snapshot(pool, third);

      assertSame(replacement, snapshot(pool, first));
      assertNotSame(secondImage, snapshot(pool, second));
      assertEquals(10, pager.readPage(first).payload().getInt());
      pool.assertNoPins();
    }
  }

  @Test
  void keepsTheVictimResidentWhenTheIncomingPageFailsItsChecksum() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long first = pager.allocatePage(dataPage(10));
      long second = pager.allocatePage(dataPage(20));
      BufferPool pool = BufferPool.create(pager, 1);

      Page firstImage = snapshot(pool, first);

      // The second page has never been cached. Flip a bit in its on-disk image.
      long lastByteOffset = (second + 1) * Page.SIZE_BYTES - 1;
      file.writeFully(lastByteOffset, ByteBuffer.wrap(new byte[] {1}));

      assertThrows(CorruptionException.class, () -> pool.pin(second));
      assertSame(firstImage, snapshot(pool, first));
      pool.assertNoPins();
    }
  }

  @Test
  void rejectsDiscardWhileAHandleIsOpen() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long pageNumber = pager.allocatePage(dataPage(10));
      BufferPool pool = BufferPool.create(pager, 1);

      try (PageRef ref = pool.pin(pageNumber)) {
        ref.replace(dataPage(99));
        assertThrows(IllegalStateException.class, pool::discardDirtyPages);
        assertEquals(99, ref.page().payload().getInt());
      }

      pool.discardDirtyPages();
      assertEquals(10, snapshot(pool, pageNumber).payload().getInt());
      pool.assertNoPins();
    }
  }

  @Test
  void rejectsInvalidCapacityAndPagerManagedPages() throws IOException {
    try (FileIO file = new SimulatedDisk()) {
      Pager pager = Pager.open(file);
      long free = pager.allocatePage(dataPage(10));
      pager.freePage(free);

      assertThrows(IllegalArgumentException.class, () -> BufferPool.create(pager, 0));

      BufferPool pool = BufferPool.create(pager, 1);
      assertThrows(IllegalArgumentException.class, () -> pool.pin(0));
      assertThrows(IllegalArgumentException.class, () -> pool.pin(free));
      pool.assertNoPins();
    }
  }

  private static Page snapshot(BufferPool pool, long pageNumber) {
    try (PageRef ref = pool.pin(pageNumber)) {
      return ref.page();
    }
  }

  private static Page dataPage(int value) {
    ByteBuffer payload = ByteBuffer.allocate(Integer.BYTES);
    payload.putInt(value);
    payload.flip();
    return Page.create(PageType.BTREE_LEAF, payload);
  }
}
