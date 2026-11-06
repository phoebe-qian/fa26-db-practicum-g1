package dbms.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Single-threaded, bounded LRU page cache. Each fetch pins a page until its handle closes.
 * The caller owns the PageStore and must keep it open until after the pool closes.
 * All page reads and writes for that store must go through this pool while it is in use.
 */
public final class BufferPool implements AutoCloseable {
    /** Successful cache hits, attempted store reads, completed evictions/writes, and current occupancy. */
    public record Statistics(long hits, long misses, long evictions, long writes,
                             int residentPages, int pinnedPages) { }

    private static final class Frame {
        private final byte[] data;
        private int pins;
        private boolean dirty;

        private Frame(byte[] data) { this.data = data; }
    }

    private final PageStore store;
    private final int capacity;
    private final Map<Long, Frame> frames = new LinkedHashMap<>(16, 0.75f, true);
    private boolean closed;
    private long hits;
    private long misses;
    private long evictions;
    private long writes;

    public BufferPool(PageStore store, int capacity) {
        this.store = Objects.requireNonNull(store);
        if (capacity <= 0) throw new IllegalArgumentException("Buffer capacity must be positive");
        this.capacity = capacity;
    }

    /** Fails without replacing any page when all frames are pinned. */
    public PageHandle fetchPage(long pageNumber) throws IOException {
        requireOpen();
        if (pageNumber < 0) throw new IllegalArgumentException("Page number must be nonnegative");
        Frame frame = frames.get(pageNumber);
        if (frame == null) {
            Map.Entry<Long, Frame> victim = null;
            if (frames.size() == capacity) {
                victim = frames.entrySet().stream().filter(entry -> entry.getValue().pins == 0)
                        .findFirst().orElseThrow(() -> new IllegalStateException("All buffer frames are pinned"));
                flush(victim.getKey(), victim.getValue());
            }
            // Keep the old mapping if reading the replacement fails.
            misses++;
            byte[] data = store.readPage(pageNumber);
            if (data.length != PageStore.PAGE_SIZE) throw new IOException("Store returned an incomplete page");
            frame = new Frame(data);
            if (victim != null) {
                frames.remove(victim.getKey());
                evictions++;
            }
            frames.put(pageNumber, frame);
        } else hits++;
        frame.pins++;
        return new PageHandle(frame);
    }

    public Statistics statistics() {
        int pinned = (int) frames.values().stream().filter(frame -> frame.pins != 0).count();
        return new Statistics(hits, misses, evictions, writes, frames.size(), pinned);
    }

    /** Writes dirty pages and forces the store. Requires all handles to be closed first. */
    public void flushAll() throws IOException {
        requireOpen();
        if (frames.values().stream().anyMatch(frame -> frame.pins != 0)) {
            throw new IllegalStateException("Cannot flush while pages are pinned");
        }
        for (var entry : frames.entrySet()) flush(entry.getKey(), entry.getValue());
        store.sync();
    }

    private void flush(long pageNumber, Frame frame) throws IOException {
        if (frame.dirty) {
            store.writePage(pageNumber, frame.data);
            writes++;
            frame.dirty = false;
        }
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Buffer pool is closed");
    }

    /** Flushes before closing. A failed close leaves the pool open for a retry. */
    @Override public void close() throws IOException {
        if (closed) return;
        flushAll();
        frames.clear();
        closed = true;
    }

    /**
     * A pin on a cached page. Use try-with-resources. Buffer views must not be used after
     * this handle closes; they refer directly to the frame. Each view has its own position.
     */
    public final class PageHandle implements AutoCloseable {
        private final Frame frame;
        private boolean released;

        private PageHandle(Frame frame) { this.frame = frame; }

        public ByteBuffer read() {
            requireActive();
            return ByteBuffer.wrap(frame.data).asReadOnlyBuffer();
        }

        /** Requests a writable view and conservatively marks the page dirty. */
        public ByteBuffer write() {
            requireActive();
            frame.dirty = true;
            return ByteBuffer.wrap(frame.data);
        }

        private void requireActive() {
            requireOpen();
            if (released) throw new IllegalStateException("Page handle is closed");
        }

        @Override public void close() {
            if (released) return;
            frame.pins--;
            released = true;
        }
    }
}
