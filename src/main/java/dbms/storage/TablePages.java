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
 * A heap page holds whole rows. Each slot starts with a null bitmap, one bit per column, then the
 * present values in column order at the width of {@link Column#type()}. An integer, including a Java
 * {@code Integer}, and a double are 8 bytes. Text is a 4-byte length and its UTF-8 bytes. A text
 * length of -1 is an overflow pointer: the next 8 bytes are the first overflow page and the next 4
 * are the total length. There is no type tag. A text value that does not fit on an empty page is
 * stored on overflow pages. A write builds new pages. Superseded versions are recycled only after the
 * catalog releases them. {@link #read} still builds a whole {@code Table}. {@link #scan} yields one
 * heap page at a time for a filter, projection, or limit.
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
    /** Text length -1, the first overflow page, and the total byte length. */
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
        if (capacity <= 0) throw new IllegalArgumentException("Buffer capacity must be positive");
        this.store = store;
        this.capacity = capacity;
        pool = new BufferPool(store, capacity);
    }

    public Reference write(Table table) throws IOException {
        requireOpen();
        // Decide every slot before allocating: a row that cannot fit leaves existing versions intact.
        List<StoredRow> rows = new ArrayList<>(table.rows().size());
        for (Row row : table.rows()) rows.add(plan(table.schema(), row));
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
            for (int i = 0; i < groups.size(); i++) storePage(heapIds.get(i), heapPage(groups.get(i)));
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
     * Rows of one version, decoded from one pinned heap page at a time.
     * The caller closes the cursor, which drops the pin.
     */
    public Cursor scan(Reference reference) {
        requireOpen();
        if (!versions.contains(reference)) throw new IllegalArgumentException("Table version has been released");
        return new Cursor(reference);
    }

    /**
     * Drops a version installed by {@link #write} and recycles its pages.
     * A catalog version still in use must not be released here.
     */
    public void release(Reference reference) {
        requireOpen();
        if (!versions.remove(reference)) throw new IllegalArgumentException("Table version has been released");
        freePages.addAll(reference.pages());
    }

    /** Rows that fit in {@code capacity} heap pages, packed the same way {@link #write} packs them. */
    public RunBuffer runBuffer() {
        requireOpen();
        return new RunBuffer(capacity);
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

    private StoredRow plan(List<Column> schema, Row row) {
        if (row.values().size() != schema.size()) {
            throw new IllegalArgumentException("Every row must match the schema width");
        }
        int columns = schema.size();
        for (int i = 0; i < columns; i++) requireValue(schema.get(i), row.values().get(i));
        boolean[] overflow = new boolean[columns];
        int[] textLength = new int[columns];
        Arrays.fill(textLength, -1);
        for (int i = 0; i < columns; i++) {
            if (row.values().get(i) instanceof String text) {
                textLength[i] = text.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        while (encodedSize(schema, row, overflow, textLength) > MAX_ROW) {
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
        return new StoredRow(schema, row, overflow, text, encodedSize(schema, row, overflow, textLength));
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

    private static byte[] heapPage(List<StoredRow> rows) throws IOException {
        byte[] page = new byte[PageStore.PAGE_SIZE];
        ByteBuffer directory = ByteBuffer.wrap(page);
        directory.position(PageHeader.SIZE);
        directory.putInt(HEAP);
        directory.putInt(rows.size());
        int offset = PageHeader.SIZE + DIRECTORY_PREFACE + rows.size() * SLOT_ENTRY;
        for (StoredRow row : rows) {
            byte[] slot = encodeRow(row);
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

    private static byte[] encodeRow(StoredRow row) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            List<Object> values = row.row.values();
            byte[] bitmap = new byte[bitmapBytes(row.schema.size())];
            for (int column = 0; column < row.schema.size(); column++) {
                if (NullValue.isNull(values.get(column))) setAbsent(bitmap, column);
            }
            output.write(bitmap);
            for (int column = 0; column < row.schema.size(); column++) {
                if (NullValue.isNull(values.get(column))) continue;
                switch (row.schema.get(column).type()) {
                    case INTEGER -> output.writeLong(asLong(values.get(column)));
                    case DOUBLE -> output.writeDouble((Double) values.get(column));
                    case TEXT -> {
                        if (row.overflow[column]) {
                            output.writeInt(-1);
                            output.writeLong(row.firstPage[column]);
                            output.writeInt(row.text[column].length);
                        } else {
                            byte[] utf8 = ((String) values.get(column)).getBytes(StandardCharsets.UTF_8);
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
            byte[] bitmap = readBitmap(input, schema.size());
            List<Object> values = new ArrayList<>(schema.size());
            for (int column = 0; column < schema.size(); column++) {
                if (isAbsent(bitmap, column)) {
                    values.add(NullValue.INSTANCE);
                    continue;
                }
                values.add(readPresent(input, schema.get(column)));
            }
            if (input.available() != 0) throw new IOException("Slot is not one complete row");
            return new Row(values);
        } catch (EOFException e) {
            throw new IOException("Slot is not one complete row");
        }
    }

    private Object readPresent(DataInputStream input, Column column) throws IOException {
        return switch (column.type()) {
            case INTEGER -> input.readLong();
            case DOUBLE -> input.readDouble();
            case TEXT -> {
                int length = input.readInt();
                if (length == -1) {
                    long first = input.readLong();
                    int total = input.readInt();
                    yield new String(readOverflow(first, total), StandardCharsets.UTF_8);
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

    private static int kind(byte[] page) {
        return ByteBuffer.wrap(page).getInt(PageHeader.SIZE);
    }

    private static int encodedSize(List<Column> schema, Row row, boolean[] overflow, int[] textLength) {
        int total = bitmapBytes(schema.size());
        List<Object> values = row.values();
        for (int i = 0; i < schema.size(); i++) {
            if (NullValue.isNull(values.get(i))) continue;
            total += switch (schema.get(i).type()) {
                case INTEGER, DOUBLE -> Long.BYTES;
                case TEXT -> overflow[i] ? POINTER_BYTES : Integer.BYTES + textLength[i];
            };
        }
        return total;
    }

    /** Column 0 is the low bit of the first byte. A set bit means that column is absent. */
    private static int bitmapBytes(int columns) { return (columns + 7) >>> 3; }

    private static void setAbsent(byte[] bitmap, int column) {
        bitmap[column >>> 3] |= (byte) (1 << (column & 7));
    }

    private static boolean isAbsent(byte[] bitmap, int column) {
        return (bitmap[column >>> 3] & (1 << (column & 7))) != 0;
    }

    private static byte[] readBitmap(DataInputStream input, int columns) throws IOException {
        byte[] bitmap = new byte[bitmapBytes(columns)];
        input.readFully(bitmap);
        return bitmap;
    }

    /** A null matches any column. Anything else must be the Java type of {@link Column#type()}. */
    private static void requireValue(Column column, Object value) {
        if (NullValue.isNull(value)) return;
        boolean matches = switch (column.type()) {
            case INTEGER -> value instanceof Long || value instanceof Integer;
            case DOUBLE -> value instanceof Double;
            case TEXT -> value instanceof String;
        };
        if (!matches) {
            throw new IllegalArgumentException(
                    "Value does not match " + column.type() + " column \"" + column.name() + "\"");
        }
    }

    private static long asLong(Object value) {
        if (value instanceof Long number) return number;
        if (value instanceof Integer number) return number.longValue();
        throw new IllegalArgumentException("Value does not match INTEGER");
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

        /**
         * Drops the heap pin without finishing the scan. Slot bytes already copied stay readable.
         * The next heap page pins again. A one-page pool needs this free frame before it can write a run.
         */
        public void unpin() { release(); }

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

    /** True when any text in the slot is an overflow pointer. The bitmap uses the column schema. */
    private static boolean overflows(byte[] slot, List<Column> schema) throws IOException {
        try (var input = new DataInputStream(new ByteArrayInputStream(slot))) {
            byte[] bitmap = readBitmap(input, schema.size());
            for (int column = 0; column < schema.size(); column++) {
                if (isAbsent(bitmap, column)) continue;
                switch (schema.get(column).type()) {
                    case INTEGER, DOUBLE -> input.skipNBytes(Long.BYTES);
                    case TEXT -> {
                        int length = input.readInt();
                        if (length == -1) return true;
                        if (length < 0) throw new IOException("Invalid text length");
                        input.skipNBytes(length);
                    }
                }
            }
        } catch (EOFException e) {
            throw new IOException("Slot is not one complete row");
        }
        return false;
    }

    /**
     * Rows accepted only while {@link #write} would still pack them into the buffer's heap pages.
     * Overflow pages are not counted; a text pointer stays on the heap page.
     */
    public final class RunBuffer {
        private final int pageLimit;
        private final List<Row> rows = new ArrayList<>();
        private int pages;
        private int used;

        private RunBuffer(int pageLimit) { this.pageLimit = pageLimit; }

        /** Adds the row when it still fits. A rejected row is not part of the run. */
        public boolean add(Row row) {
            int needed = SLOT_ENTRY + plan(row).encodedSize();
            int nextPages;
            int nextUsed;
            if (rows.isEmpty()) {
                nextPages = 1;
                nextUsed = PageHeader.SIZE + DIRECTORY_PREFACE + needed;
            } else if (used + needed > PageStore.PAGE_SIZE) {
                nextPages = pages + 1;
                nextUsed = PageHeader.SIZE + DIRECTORY_PREFACE + needed;
            } else {
                nextPages = pages;
                nextUsed = used + needed;
            }
            if (nextPages > pageLimit) return false;
            pages = nextPages;
            used = nextUsed;
            rows.add(row);
            return true;
        }

        /** Copies the accepted rows and clears the run. */
        public List<Row> drain() {
            List<Row> copy = new ArrayList<>(rows);
            rows.clear();
            pages = 0;
            used = 0;
            return copy;
        }
    }

    /** One row, with the texts that are pointers already chosen. Page ids are filled before the heap page is written. */
    private static final class StoredRow {
        private final List<Column> schema;
        private final Row row;
        private final boolean[] overflow;
        private final byte[][] text;
        private final long[] firstPage;
        private final int encodedSize;

        private StoredRow(List<Column> schema, Row row, boolean[] overflow, byte[][] text, int encodedSize) {
            this.schema = schema;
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
