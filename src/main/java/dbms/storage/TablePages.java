package dbms.storage;

import dbms.data.Column;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Table;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Immutable table versions encoded across cached pages. Metadata lives in the session's catalog.
 * A heap page holds whole rows. A text value that does not fit on an empty page is stored on
 * overflow pages. A write builds new pages. Superseded versions are recycled only after the catalog
 * releases them. {@link #read(Reference)} still builds a whole {@code Table}. {@link #scan} yields one heap page
 * at a time for a filter, projection, or limit. {@link #read(Reference, long, int)} decodes the one slot an
 * index entry names.
 */
public final class TablePages implements AutoCloseable {
    public record Reference(List<Column> schema, int rowCount, int byteLength, List<Long> pages) {
        public Reference {
            schema = List.copyOf(schema);
            pages = List.copyOf(pages);
        }
    }

    /** Heap page: slot directory, then one complete row per slot. */
    private static final int HEAP = 1;
    /** Overflow page: the bytes of one text value, chained by the next page id. */
    private static final int OVERFLOW = 2;
    private static final long NO_PAGE = -1L;
    /** Page kind and slot count, both big-endian, immediately after the checksum header. */
    private static final int DIRECTORY_PREFACE = 8;
    private static final int SLOT_ENTRY = 8;
    /** Length sentinel, first overflow page, and total byte length. */
    private static final int POINTER_BYTES = Integer.BYTES + Long.BYTES + Integer.BYTES;
    private static final int OVERFLOW_HEADER = PageHeader.SIZE + Integer.BYTES + Long.BYTES;
    private static final int OVERFLOW_CAPACITY = PageStore.PAGE_SIZE - OVERFLOW_HEADER;
    /** Largest row that fits in the single slot of an empty heap page. */
    private static final int MAX_ROW = PageStore.PAGE_SIZE - PageHeader.SIZE - DIRECTORY_PREFACE - SLOT_ENTRY;

    private final PageStore store;
    private final BufferPool pool;
    private final int capacity;
    private final Set<Reference> versions = new HashSet<>();
    private final ArrayDeque<Long> freePages = new ArrayDeque<>();
    private boolean closed;

    /** Owns the supplied store. Close this adapter after its last use. */
    public TablePages(PageStore store, int capacity) {
        this.store = store;
        pool = new BufferPool(store, capacity);
        this.capacity = capacity;
    }

    public int capacity() {
        requireOpen();
        return capacity;
    }

    public int heapPages(Table table) throws IOException {
        requireOpen();
        List<StoredRow> rows = new ArrayList<>(table.rows().size());
        for (Row row : table.rows()) rows.add(plan(row, table.schema()));
        return pack(rows).size();
    }

    public Reference write(Table table) throws IOException {
        requireOpen();
        // Decide every slot before allocating: a row that cannot fit leaves existing versions intact.
        List<StoredRow> rows = new ArrayList<>(table.rows().size());
        for (Row row : table.rows()) rows.add(plan(row, table.schema()));
        if (rows.isEmpty()) {
            Reference reference = new Reference(table.schema(), 0, 0, List.of());
            versions.add(reference);
            return reference;
        }
        List<List<StoredRow>> groups = pack(rows);
        List<Long> allocated = new ArrayList<>();
        try {
            List<Long> heapIds = new ArrayList<>(groups.size());
            for (int i = 0; i < groups.size(); i++) heapIds.add(takePage(allocated));
            List<Long> overflowIds = new ArrayList<>();
            for (StoredRow row : rows) writeOverflow(row, allocated, overflowIds);
            for (int i = 0; i < groups.size(); i++) storePage(heapIds.get(i), heapPage(groups.get(i), table.schema()));
            List<Long> ids = new ArrayList<>(heapIds.size() + overflowIds.size());
            ids.addAll(heapIds);
            ids.addAll(overflowIds);
            int bytes = rows.stream().mapToInt(StoredRow::encodedSize).sum();
            Reference reference = new Reference(table.schema(), rows.size(), bytes, ids);
            versions.add(reference);
            return reference;
        } catch (IOException | RuntimeException e) {
            freePages.addAll(allocated);
            throw e;
        }
    }

    public Table read(Reference reference) throws IOException {
        requireOpen();
        if (!versions.contains(reference)) throw new IllegalArgumentException("Table version has been released");
        List<byte[]> slots = new ArrayList<>(reference.rowCount());
        for (long id : reference.pages()) {
            byte[] page = copyPage(id);
            if (kind(page) == OVERFLOW) continue;
            if (kind(page) != HEAP) throw new IOException("Unknown page kind");
            slots.addAll(slotsOf(page));
        }
        if (slots.size() != reference.rowCount()) throw new IOException("Row count does not match the heap pages");
        List<Row> rows = new ArrayList<>(slots.size());
        for (byte[] slot : slots) rows.add(decodeRow(slot, reference.schema()));
        return new Table(reference.schema(), rows);
    }

    /**
     * The row in one slot of one heap page of a version the caller has not released. The heap page is
     * pinned only while that slot is copied, so an overflow pointer is followed after it is unpinned.
     */
    public Row read(Reference reference, long page, int slot) throws IOException {
        requireOpen();
        byte[] bytes;
        try (var handle = pool.fetchPage(page)) {
            bytes = slotOf(handle.read(), slot);
        }
        return decodeRow(bytes, reference.schema());
    }

    /**
     * Rows of one version, decoded from one pinned heap page at a time.
     * The caller closes the cursor, which drops the pin.
     */
    public Cursor scan(Reference reference) {
        requireOpen();
        if (!versions.contains(reference)) throw new IllegalArgumentException("Table version has been released");
        return new Cursor(reference);
    }

    /**
     * Registers page lists that are already in the file. Each listed page is read, and a bad checksum fails.
     * A page the lists do not name is reusable when its checksum matches, and left unused when it does not.
     */
    public void install(Collection<Reference> committed) throws IOException {
        requireOpen();
        Set<Long> used = new HashSet<>();
        for (Reference reference : committed) {
            versions.add(reference);
            used.addAll(reference.pages());
            read(reference);
        }
        if (!(store instanceof FilePageStore files)) return;
        for (long id = 0; id < files.pageCount(); id++) {
            if (used.contains(id)) continue;
            try {
                store.readPage(id);
                freePages.add(id);
            } catch (IOException ignored) {
                // A torn page that no committed list names is an unpublished version.
            }
        }
    }

    /** Writes every dirty page and forces the store. */
    public void flush() throws IOException {
        requireOpen();
        pool.flushAll();
    }

    /** Retain current and transaction-snapshot versions; recycle all other pages. */
    public void retain(Collection<Reference> retained) {
        requireOpen();
        Set<Reference> keep = new HashSet<>(retained);
        versions.removeIf(reference -> {
            if (keep.contains(reference)) return false;
            freePages.addAll(reference.pages());
            return true;
        });
    }

    public BufferPool.Statistics statistics() { return pool.statistics(); }

    private StoredRow plan(Row row, List<Column> schema) {
        int columns = row.values().size();
        boolean[] overflow = new boolean[columns];
        int[] textLength = new int[columns];
        Arrays.fill(textLength, -1);
        for (int i = 0; i < columns; i++) {
            Object value = row.valueAt(i);
            if (NullValue.isNull(value)) continue;
            Column column = schema.get(i);
            boolean matches = switch (column.type()) {
                case INTEGER -> value instanceof Long || value instanceof Integer;
                case DOUBLE -> value instanceof Double || value instanceof Long || value instanceof Integer;
                case TEXT -> value instanceof String;
            };
            if (!matches) {
                throw new IllegalArgumentException("Value '" + value + "' does not match "
                        + column.type() + " column " + column.name());
            }
            if (value instanceof String text) {
                textLength[i] = text.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        while (encodedSize(row, schema, overflow, textLength) > MAX_ROW) {
            int victim = -1;
            int largest = -1;
            for (int i = 0; i < columns; i++) {
                if (textLength[i] > largest && !overflow[i]) {
                    largest = textLength[i];
                    victim = i;
                }
            }
            if (victim < 0) throw new IllegalArgumentException("Row does not fit in a page");
            overflow[victim] = true;
        }
        byte[][] text = new byte[columns][];
        for (int i = 0; i < columns; i++) {
            if (overflow[i]) text[i] = ((String) row.values().get(i)).getBytes(StandardCharsets.UTF_8);
        }
        return new StoredRow(row, overflow, text, encodedSize(row, schema, overflow, textLength));
    }

    /** Groups whole rows into pages. A row that does not fit in the remainder starts the next page. */
    private static List<List<StoredRow>> pack(List<StoredRow> rows) {
        List<List<StoredRow>> groups = new ArrayList<>();
        List<StoredRow> current = new ArrayList<>();
        int used = PageHeader.SIZE + DIRECTORY_PREFACE;
        for (StoredRow row : rows) {
            int needed = SLOT_ENTRY + row.encodedSize;
            if (used + needed > PageStore.PAGE_SIZE) {
                groups.add(current);
                current = new ArrayList<>();
                used = PageHeader.SIZE + DIRECTORY_PREFACE;
            }
            current.add(row);
            used += needed;
        }
        groups.add(current);
        return groups;
    }

    private void writeOverflow(StoredRow row, List<Long> allocated, List<Long> overflowIds) throws IOException {
        for (int column = 0; column < row.overflow.length; column++) {
            if (!row.overflow[column]) continue;
            byte[] utf8 = row.text[column];
            int count = utf8.length == 0 ? 1 : (utf8.length + OVERFLOW_CAPACITY - 1) / OVERFLOW_CAPACITY;
            long[] chain = new long[count];
            for (int i = 0; i < count; i++) {
                chain[i] = takePage(allocated);
                overflowIds.add(chain[i]);
            }
            row.firstPage[column] = chain[0];
            int offset = 0;
            for (int i = 0; i < count; i++) {
                int length = Math.min(OVERFLOW_CAPACITY, utf8.length - offset);
                long next = i + 1 < count ? chain[i + 1] : NO_PAGE;
                storePage(chain[i], overflowPage(next, utf8, offset, length));
                offset += length;
            }
        }
    }

    private static byte[] heapPage(List<StoredRow> rows, List<Column> schema) throws IOException {
        byte[] page = new byte[PageStore.PAGE_SIZE];
        ByteBuffer directory = ByteBuffer.wrap(page);
        directory.position(PageHeader.SIZE);
        directory.putInt(HEAP);
        directory.putInt(rows.size());
        int offset = PageHeader.SIZE + DIRECTORY_PREFACE + rows.size() * SLOT_ENTRY;
        for (StoredRow row : rows) {
            byte[] slot = encodeRow(row, schema);
            if (slot.length != row.encodedSize || offset + slot.length > page.length) {
                throw new IOException("Slot extends outside its page");
            }
            directory.putInt(offset);
            directory.putInt(slot.length);
            System.arraycopy(slot, 0, page, offset, slot.length);
            offset += slot.length;
        }
        PageHeader.stamp(page);
        return page;
    }

    private static byte[] overflowPage(long next, byte[] data, int offset, int length) {
        byte[] page = new byte[PageStore.PAGE_SIZE];
        ByteBuffer buffer = ByteBuffer.wrap(page);
        buffer.position(PageHeader.SIZE);
        buffer.putInt(OVERFLOW);
        buffer.putLong(next);
        buffer.put(data, offset, length);
        PageHeader.stamp(page);
        return page;
    }

    private static int bitmapSize(int columns) {
        return (columns + 7) / 8;
    }

    private static boolean isNull(byte[] bitmap, int column) {
        return (bitmap[column / 8] & (1 << (column % 8))) != 0;
    }

    private static byte[] encodeRow(StoredRow row, List<Column> schema) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            byte[] bitmap = new byte[bitmapSize(schema.size())];
            for (int column = 0; column < schema.size(); column++) {
                if (NullValue.isNull(row.row.valueAt(column))) {
                    bitmap[column / 8] |= (byte) (1 << (column % 8));
                }
            }
            output.write(bitmap);
            for (int column = 0; column < schema.size(); column++) {
                if (isNull(bitmap, column)) continue;
                Object value = row.row.valueAt(column);
                if (row.overflow[column]) {
                    output.writeInt(-1);
                    output.writeLong(row.firstPage[column]);
                    output.writeInt(row.text[column].length);
                } else {
                    switch (schema.get(column).type()) {
                        case INTEGER -> output.writeLong(((Number) value).longValue());
                        case DOUBLE -> output.writeDouble(((Number) value).doubleValue());
                        case TEXT -> {
                            byte[] utf8 = ((String) value).getBytes(StandardCharsets.UTF_8);
                            output.writeInt(utf8.length);
                            output.write(utf8);
                        }
                    }
                }
            }
        }
        return bytes.toByteArray();
    }

    private Row decodeRow(byte[] slot, List<Column> schema) throws IOException {
        try (var input = new DataInputStream(new ByteArrayInputStream(slot))) {
            byte[] bitmap = new byte[bitmapSize(schema.size())];
            input.readFully(bitmap);
            List<Object> values = new ArrayList<>(schema.size());
            for (int column = 0; column < schema.size(); column++) {
                if (isNull(bitmap, column)) values.add(NullValue.INSTANCE);
                else values.add(readValue(input, schema.get(column)));
            }
            if (input.available() != 0) throw new IOException("Slot is not one complete row");
            return new Row(values);
        } catch (EOFException e) {
            throw new IOException("Slot is not one complete row");
        }
    }

    private Object readValue(DataInputStream input, Column column) throws IOException {
        return switch (column.type()) {
            case INTEGER -> input.readLong();
            case DOUBLE -> input.readDouble();
            case TEXT -> {
                int length = input.readInt();
                if (length == -1) {
                    long first = input.readLong();
                    yield new String(readOverflow(first, input.readInt()), StandardCharsets.UTF_8);
                }
                if (length < 0 || length > input.available()) throw new IOException("Invalid text length");
                yield new String(input.readNBytes(length), StandardCharsets.UTF_8);
            }
        };
    }

    private byte[] readOverflow(long first, int length) throws IOException {
        if (length < 0) throw new IOException("Invalid text length");
        byte[] out = new byte[length];
        int filled = 0;
        long id = first;
        Set<Long> seen = new HashSet<>();
        while (true) {
            if (id < 0) throw new IOException("Overflow ended early");
            if (!seen.add(id)) throw new IOException("Overflow page cycle");
            byte[] page = copyPage(id);
            ByteBuffer buffer = ByteBuffer.wrap(page);
            buffer.position(PageHeader.SIZE);
            if (buffer.getInt() != OVERFLOW) throw new IOException("Expected an overflow page");
            long next = buffer.getLong();
            int chunk = Math.min(OVERFLOW_CAPACITY, length - filled);
            buffer.get(out, filled, chunk);
            filled += chunk;
            if (filled == length) {
                if (next != NO_PAGE) throw new IOException("Overflow longer than its pointer");
                return out;
            }
            id = next;
        }
    }

    private static List<byte[]> slotsOf(byte[] page) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(page);
        buffer.position(PageHeader.SIZE);
        if (buffer.getInt() != HEAP) throw new IOException("Expected a heap page");
        int count = buffer.getInt();
        int maxSlots = (page.length - PageHeader.SIZE - DIRECTORY_PREFACE) / SLOT_ENTRY;
        if (count < 0 || count > maxSlots) throw new IOException("Invalid slot directory");
        int packed = PageHeader.SIZE + DIRECTORY_PREFACE + count * SLOT_ENTRY;
        List<byte[]> slots = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int offset = buffer.getInt();
            int length = buffer.getInt();
            if (length < 0 || offset < packed || (long) offset + length > page.length) {
                throw new IOException("Slot extends outside its page");
            }
            slots.add(Arrays.copyOfRange(page, offset, offset + length));
        }
        return slots;
    }

    /** The bytes of one slot, checked the way {@link #slotsOf} checks every slot. */
    private static byte[] slotOf(ByteBuffer page, int slot) throws IOException {
        if (page.getInt(PageHeader.SIZE) != HEAP) throw new IOException("Expected a heap page");
        int count = page.getInt(PageHeader.SIZE + Integer.BYTES);
        int maxSlots = (PageStore.PAGE_SIZE - PageHeader.SIZE - DIRECTORY_PREFACE) / SLOT_ENTRY;
        if (count < 0 || count > maxSlots) throw new IOException("Invalid slot directory");
        if (slot < 0 || slot >= count) throw new IOException("No slot " + slot + " on this heap page");
        int entry = PageHeader.SIZE + DIRECTORY_PREFACE + slot * SLOT_ENTRY;
        int offset = page.getInt(entry);
        int length = page.getInt(entry + Integer.BYTES);
        int packed = PageHeader.SIZE + DIRECTORY_PREFACE + count * SLOT_ENTRY;
        if (length < 0 || offset < packed || (long) offset + length > PageStore.PAGE_SIZE) {
            throw new IOException("Slot extends outside its page");
        }
        byte[] bytes = new byte[length];
        page.get(offset, bytes);
        return bytes;
    }

    private static int kind(byte[] page) {
        return ByteBuffer.wrap(page).getInt(PageHeader.SIZE);
    }

    private static int encodedSize(Row row, List<Column> schema, boolean[] overflow, int[] textLength) {
        int total = bitmapSize(schema.size());
        for (int i = 0; i < schema.size(); i++) {
            if (NullValue.isNull(row.valueAt(i))) continue;
            total += switch (schema.get(i).type()) {
                case INTEGER -> Long.BYTES;
                case DOUBLE -> Double.BYTES;
                case TEXT -> overflow[i] ? POINTER_BYTES : Integer.BYTES + textLength[i];
            };
        }
        return total;
    }

    private long takePage(List<Long> allocated) throws IOException {
        long id = freePages.isEmpty() ? store.allocatePage() : freePages.removeFirst();
        allocated.add(id);
        return id;
    }

    private void storePage(long id, byte[] page) throws IOException {
        try (var handle = pool.fetchPage(id)) {
            handle.write().put(page);
        }
    }

    private byte[] copyPage(long id) throws IOException {
        try (var handle = pool.fetchPage(id)) {
            byte[] page = new byte[PageStore.PAGE_SIZE];
            handle.read().get(page);
            return page;
        }
    }

    @Override public void close() throws IOException {
        if (closed) return;
        pool.close();
        store.close();
        versions.clear();
        freePages.clear();
        closed = true;
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Table storage is closed");
    }

    /**
     * One heap page stays pinned while its rows are handed out. Overflow pages are pinned only while
     * that row is built, then unpinned before the row is returned. The heap page is unpinned before
     * the next one. A one-page pool cannot hold the heap page and an overflow page together, so the
     * heap pin is dropped for the overflow read and taken again before the row is returned.
     */
    public final class Cursor implements AutoCloseable {
        private final Reference reference;
        private int nextPage;
        private BufferPool.PageHandle handle;
        private long pinnedId = -1;
        private List<byte[]> slots = List.of();
        private int slot;
        private Row current;
        private boolean finished;
        private boolean closed;

        private Cursor(Reference reference) { this.reference = reference; }

        public List<Column> schema() { return reference.schema(); }

        public Row row() { return current; }

        /** The heap page that holds {@link #row}. */
        public long page() { return pinnedId; }

        /** The slot number of {@link #row} on {@link #page}. */
        public int slot() { return slot - 1; }

        /** Releases the heap pin before an operation needs the full buffer pool. */
        public void releaseHeap() {
            release();
        }

        /** The next row, or false when every heap page has been handed out. */
        public boolean advance() throws IOException {
            if (closed) throw new IllegalStateException("Table cursor is closed");
            if (finished) return false;
            while (true) {
                if (slot >= slots.size()) {
                    if (!openNextHeap()) {
                        finished = true;
                        current = null;
                        return false;
                    }
                    continue;
                }
                byte[] bytes = slots.get(slot++);
                boolean spilled = overflows(bytes, reference.schema());
                if (spilled) release();
                current = decodeRow(bytes, reference.schema());
                if (spilled) handle = pool.fetchPage(pinnedId);
                return true;
            }
        }

        @Override public void close() {
            if (closed) return;
            release();
            closed = true;
        }

        /** Heap pages are a prefix of the version. The first overflow page ends the scan. */
        private boolean openNextHeap() throws IOException {
            release();
            slots = List.of();
            slot = 0;
            List<Long> ids = reference.pages();
            while (nextPage < ids.size()) {
                long id = ids.get(nextPage++);
                BufferPool.PageHandle opened = pool.fetchPage(id);
                byte[] page = new byte[PageStore.PAGE_SIZE];
                opened.read().get(page);
                int pageKind = kind(page);
                if (pageKind == OVERFLOW) {
                    opened.close();
                    nextPage = ids.size();
                    return false;
                }
                if (pageKind != HEAP) {
                    opened.close();
                    throw new IOException("Unknown page kind");
                }
                handle = opened;
                pinnedId = id;
                slots = slotsOf(page);
                if (!slots.isEmpty()) return true;
                release();
            }
            return false;
        }

        private void release() {
            if (handle == null) return;
            handle.close();
            handle = null;
        }
    }

    /** True when any value in the slot is an overflow pointer. */
    private static boolean overflows(byte[] slot, List<Column> schema) throws IOException {
        try (var input = new DataInputStream(new ByteArrayInputStream(slot))) {
            byte[] bitmap = new byte[bitmapSize(schema.size())];
            input.readFully(bitmap);
            for (int column = 0; column < schema.size(); column++) {
                if (isNull(bitmap, column)) continue;
                switch (schema.get(column).type()) {
                    case INTEGER -> input.skipNBytes(Long.BYTES);
                    case DOUBLE -> input.skipNBytes(Double.BYTES);
                    case TEXT -> {
                        int length = input.readInt();
                        if (length == -1) return true;
                        if (length < 0) throw new IOException("Invalid text length");
                        input.skipNBytes(length);
                    }
                }
            }
            if (input.available() != 0) throw new IOException("Slot is not one complete row");
        } catch (EOFException e) {
            throw new IOException("Slot is not one complete row");
        }
        return false;
    }

    /** One row, with the texts that are pointers already chosen. Page ids are filled before the heap page is written. */
    private static final class StoredRow {
        private final Row row;
        private final boolean[] overflow;
        private final byte[][] text;
        private final long[] firstPage;
        private final int encodedSize;

        private StoredRow(Row row, boolean[] overflow, byte[][] text, int encodedSize) {
            this.row = row;
            this.overflow = overflow;
            this.text = text;
            this.encodedSize = encodedSize;
            firstPage = new long[overflow.length];
            Arrays.fill(firstPage, NO_PAGE);
        }

        private int encodedSize() { return encodedSize; }
    }
}
