package dbms;

import dbms.storage.BufferPool;
import dbms.storage.FilePageStore;
import dbms.storage.PageHeader;
import dbms.storage.PageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ReadOnlyBufferException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BufferPoolTest {
    private static final class MemoryStore implements PageStore {
        private final List<byte[]> pages = new ArrayList<>();
        private int reads;
        private int writes;
        private int syncs;
        private boolean failRead;
        private boolean failWrite;
        private boolean failSync;

        @Override public long allocatePage() {
            pages.add(new byte[PAGE_SIZE]);
            return pages.size() - 1;
        }

        @Override public byte[] readPage(long pageNumber) throws IOException {
            if (failRead) throw new IOException("Read failed");
            reads++;
            return pages.get(Math.toIntExact(pageNumber)).clone();
        }

        @Override public void writePage(long pageNumber, byte[] data) throws IOException {
            if (failWrite) throw new IOException("Write failed");
            writes++;
            pages.set(Math.toIntExact(pageNumber), data.clone());
        }

        @Override public void sync() throws IOException {
            if (failSync) throw new IOException("Sync failed");
            syncs++;
        }

        @Override public void close() { }
    }

    @Test void repeatedFetchSharesAFrameAndReadsOnlyOnce() throws IOException {
        var store = new MemoryStore();
        long id = store.allocatePage();
        try (var pool = new BufferPool(store, 1)) {
            try (var first = pool.fetchPage(id); var second = pool.fetchPage(id)) {
                first.write().putInt(0, 42);
                assertEquals(42, second.read().getInt(0));
                assertThrows(ReadOnlyBufferException.class, () -> second.read().put(0, (byte) 0));
                first.read().position(100);
                assertEquals(0, second.read().position());
            }
            try (var page = pool.fetchPage(id)) {
                assertEquals(42, page.read().getInt(0));
            }
            assertEquals(1, store.reads);
        }
        assertEquals(1, store.writes);
        assertEquals(1, store.syncs);
    }

    @Test void evictsLeastRecentlyFetchedUnpinnedPage() throws IOException {
        var store = new MemoryStore();
        for (int i = 0; i < 3; i++) store.allocatePage();
        try (var pool = new BufferPool(store, 2)) {
            pool.fetchPage(0).close();
            pool.fetchPage(1).close();
            pool.fetchPage(0).close(); // 1 is now the least recently fetched.
            pool.fetchPage(2).close();
            pool.fetchPage(0).close();
            assertEquals(3, store.reads);
            pool.fetchPage(1).close();
            assertEquals(4, store.reads);
        }
        assertEquals(0, store.writes); // Clean eviction does not write.
    }

    @Test void pinCountsPreventEvictionUntilEveryHandleCloses() throws IOException {
        var store = new MemoryStore();
        store.allocatePage();
        store.allocatePage();
        try (var pool = new BufferPool(store, 1)) {
            var first = pool.fetchPage(0);
            var second = pool.fetchPage(0);
            first.close();
            first.close(); // Repeated close must not release the second handle's pin.
            assertThrows(IllegalStateException.class, () -> pool.fetchPage(1));
            assertEquals(1, store.reads);
            assertThrows(IllegalStateException.class, first::read);
            assertThrows(IllegalStateException.class, first::write);
            second.close();
            pool.fetchPage(1).close();
            assertEquals(2, store.reads);
        }
    }

    @Test void skipsPinnedVictimAndFlushesDirtyEviction() throws IOException {
        var store = new MemoryStore();
        for (int i = 0; i < 3; i++) store.allocatePage();
        try (var pool = new BufferPool(store, 2)) {
            try (var pinned = pool.fetchPage(0)) {
                try (var page = pool.fetchPage(1)) { page.write().put(0, (byte) 7); }
                pool.fetchPage(2).close();
                assertEquals(7, store.pages.get(1)[0]);
                assertEquals(0, pinned.read().get(0));
                assertEquals(1, store.writes);
            }
            try (var page = pool.fetchPage(1)) { assertEquals(7, page.read().get(0)); }
        }
    }

    @Test void failedEvictionWriteKeepsDirtyPageForRetry() throws IOException {
        var store = new MemoryStore();
        store.allocatePage();
        store.allocatePage();
        try (var pool = new BufferPool(store, 1)) {
            try (var page = pool.fetchPage(0)) { page.write().put(0, (byte) 8); }
            store.failWrite = true;
            assertThrows(IOException.class, () -> pool.fetchPage(1));
            try (var page = pool.fetchPage(0)) { assertEquals(8, page.read().get(0)); }
            assertEquals(1, store.reads);
            store.failWrite = false;
            pool.fetchPage(1).close();
            assertEquals(8, store.pages.get(0)[0]);
        }
    }

    @Test void failedReplacementReadKeepsOldPageCached() throws IOException {
        var store = new MemoryStore();
        store.allocatePage();
        store.allocatePage();
        try (var pool = new BufferPool(store, 1)) {
            try (var page = pool.fetchPage(0)) { page.write().put(0, (byte) 9); }
            store.failRead = true;
            assertThrows(IOException.class, () -> pool.fetchPage(1));
            try (var page = pool.fetchPage(0)) { assertEquals(9, page.read().get(0)); }
            store.failRead = false;
            pool.fetchPage(1).close();
            assertEquals(1, store.writes);
        }
    }

    @Test void flushAndCloseRequireUnpinnedPagesAndCanBeRetried() throws IOException {
        var store = new MemoryStore();
        store.allocatePage();
        var pool = new BufferPool(store, 1);
        var page = pool.fetchPage(0);
        page.write().put(0, (byte) 3);
        assertThrows(IllegalStateException.class, pool::flushAll);
        assertThrows(IllegalStateException.class, pool::close);
        assertEquals(0, store.writes);
        page.close();
        store.failWrite = true;
        assertThrows(IOException.class, pool::close);
        store.failWrite = false;
        store.failSync = true;
        assertThrows(IOException.class, pool::close);
        store.failSync = false;
        pool.close();
        pool.close();
        assertEquals(3, store.pages.get(0)[0]);
        assertEquals(1, store.writes);
        assertEquals(1, store.syncs);
        assertThrows(IllegalStateException.class, () -> pool.fetchPage(0));
        assertThrows(IllegalStateException.class, pool::flushAll);
    }

    @Test void flushAllKeepsPagesCachedAndDoesNotRewriteCleanPages() throws IOException {
        var store = new MemoryStore();
        store.allocatePage();
        try (var pool = new BufferPool(store, 1)) {
            try (var page = pool.fetchPage(0)) { page.write().put(0, (byte) 5); }
            pool.flushAll();
            pool.flushAll();
            try (var page = pool.fetchPage(0)) { assertEquals(5, page.read().get(0)); }
            assertEquals(1, store.reads);
            assertEquals(1, store.writes);
        }
    }

    @Test void validatesCapacityAndPageNumbers() throws IOException {
        var store = new MemoryStore();
        assertThrows(IllegalArgumentException.class, () -> new BufferPool(store, 0));
        assertThrows(IllegalArgumentException.class, () -> new BufferPool(store, -1));
        try (var pool = new BufferPool(store, 1)) {
            assertThrows(IllegalArgumentException.class, () -> pool.fetchPage(-1));
            assertEquals(0, store.reads);
        }
    }

    @Test void dirtyPagesSurviveEvictionAndPoolCloseOnDisk(@TempDir Path directory) throws IOException {
        Path path = directory.resolve("pages.db");
        try (var store = new FilePageStore(path); var pool = new BufferPool(store, 1)) {
            long first = store.allocatePage();
            long second = store.allocatePage();
            try (var page = pool.fetchPage(first)) { putPayload(page, 123); }
            try (var page = pool.fetchPage(second)) { putPayload(page, 456); }
        }
        try (var store = new FilePageStore(path); var pool = new BufferPool(store, 1)) {
            try (var page = pool.fetchPage(0)) { assertEquals(123, payload(page)); }
            try (var page = pool.fetchPage(1)) { assertEquals(456, payload(page)); }
        }
    }

    /** Stores an int in the payload and stamps the same header the store checks. */
    private static void putPayload(BufferPool.PageHandle page, int value) {
        var buffer = page.write();
        buffer.position(PageHeader.SIZE);
        buffer.putInt(value);
        PageHeader.stamp(buffer.array());
    }

    /** The int stored by {@link #putPayload}. */
    private static int payload(BufferPool.PageHandle page) {
        var buffer = page.read();
        buffer.position(PageHeader.SIZE);
        return buffer.getInt();
    }

    @Test void failedFlushKeepsDirtyPageAvailableForRetry() throws IOException {
        var store = new MemoryStore();
        store.allocatePage();

        try (var pool = new BufferPool(store, 1)) {
            try (var page = pool.fetchPage(0)) {
                page.write().putInt(0, 1234);
            }

            store.failWrite = true;
            assertThrows(IOException.class, pool::flushAll);

            try (var page = pool.fetchPage(0)) {
                assertEquals(1234, page.read().getInt(0));
            }

            assertEquals(0, store.writes);

            store.failWrite = false;
            pool.flushAll();

            assertEquals(1234,
                    java.nio.ByteBuffer.wrap(store.pages.get(0)).getInt(0));
            assertEquals(1, store.writes);
        }
    }
}
