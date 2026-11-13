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
 * releases them. This adapter materializes tables for the existing evaluator; it is not a streaming executor.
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
    /** Tag, first overflow page, and total byte length. */
    private static final int POINTER_BYTES = 1 + Long.BYTES + Integer.BYTES;
    private static final int OVERFLOW_HEADER = PageHeader.SIZE + Integer.BYTES + Long.BYTES;
    private static final int OVERFLOW_CAPACITY = PageStore.PAGE_SIZE - OVERFLOW_HEADER;
    /** Largest row that fits in the single slot of an empty heap page. */
    private static final int MAX_ROW = PageStore.PAGE_SIZE - PageHeader.SIZE - DIRECTORY_PREFACE - SLOT_ENTRY;

    private final PageStore store;
    private final BufferPool pool;
    private final Set<Reference> versions = new HashSet<>();
    private final ArrayDeque<Long> freePages = new ArrayDeque<>();
    private boolean closed;

    /** Owns the supplied store. Close this adapter after its last use. */
    public TablePages(PageStore store, int capacity) {
        this.store = store;
        pool = new BufferPool(store, capacity);
    }

    public Reference write(Table table) throws IOException {
        requireOpen();
        // Decide every slot before allocating: a row that cannot fit leaves existing versions intact.
        List<StoredRow> rows = new ArrayList<>(table.rows().size());
        for (Row row : table.rows()) rows.add(plan(row));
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
        for (byte[] slot : slots) rows.add(decodeRow(slot, reference.schema().size()));
        return new Table(reference.schema(), rows);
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

    private StoredRow plan(Row row) {
        int columns = row.values().size();
        boolean[] overflow = new boolean[columns];
        int[] textLength = new int[columns];
        Arrays.fill(textLength, -1);
        for (int i = 0; i < columns; i++) {
            if (row.values().get(i) instanceof String text) {
                textLength[i] = text.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        while (encodedSize(row, overflow, textLength) > MAX_ROW) {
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
        return new StoredRow(row, overflow, text, encodedSize(row, overflow, textLength));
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
            for (int column = 0; column < values.size(); column++) {
                if (row.overflow[column]) {
                    output.writeByte(9);
                    output.writeLong(row.firstPage[column]);
                    output.writeInt(row.text[column].length);
                } else {
                    writeInline(output, values.get(column));
                }
            }
        }
        return bytes.toByteArray();
    }

    private static void writeInline(DataOutputStream output, Object value) throws IOException {
        if (NullValue.isNull(value)) output.writeByte(0);
        else if (value instanceof Long number) { output.writeByte(1); output.writeLong(number); }
        else if (value instanceof Double number) { output.writeByte(2); output.writeDouble(number); }
        else if (value instanceof String text) {
            output.writeByte(3);
            byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
            output.writeInt(utf8.length);
            output.write(utf8);
        } else if (value instanceof Integer number) { output.writeByte(4); output.writeInt(number); }
        else if (value instanceof Float number) { output.writeByte(5); output.writeFloat(number); }
        else if (value instanceof Boolean flag) { output.writeByte(6); output.writeBoolean(flag); }
        else if (value instanceof Short number) { output.writeByte(7); output.writeShort(number); }
        else if (value instanceof Byte number) { output.writeByte(8); output.writeByte(number); }
        else throw new IllegalArgumentException("Cannot store value of type " + value.getClass().getName());
    }

    private Row decodeRow(byte[] slot, int columns) throws IOException {
        try (var input = new DataInputStream(new ByteArrayInputStream(slot))) {
            List<Object> values = new ArrayList<>(columns);
            for (int column = 0; column < columns; column++) values.add(readValue(input));
            if (input.available() != 0) throw new IOException("Slot is not one complete row");
            return new Row(values);
        } catch (EOFException e) {
            throw new IOException("Slot is not one complete row");
        }
    }

    private Object readValue(DataInputStream input) throws IOException {
        return switch (input.readUnsignedByte()) {
            case 0 -> NullValue.INSTANCE;
            case 1 -> input.readLong();
            case 2 -> input.readDouble();
            case 3 -> {
                int length = input.readInt();
                if (length < 0 || length > input.available()) throw new IOException("Invalid text length");
                yield new String(input.readNBytes(length), StandardCharsets.UTF_8);
            }
            case 4 -> input.readInt();
            case 5 -> input.readFloat();
            case 6 -> input.readBoolean();
            case 7 -> input.readShort();
            case 8 -> input.readByte();
            case 9 -> {
                long first = input.readLong();
                int length = input.readInt();
                yield new String(readOverflow(first, length), StandardCharsets.UTF_8);
            }
            default -> throw new IOException("Unknown stored value type");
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

    private static int encodedSize(Row row, boolean[] overflow, int[] textLength) {
        int total = 0;
        List<Object> values = row.values();
        for (int i = 0; i < values.size(); i++) {
            if (textLength[i] >= 0) total += overflow[i] ? POINTER_BYTES : 1 + Integer.BYTES + textLength[i];
            else total += inlineSize(values.get(i));
        }
        return total;
    }

    private static int inlineSize(Object value) {
        if (NullValue.isNull(value)) return 1;
        if (value instanceof Long) return 1 + Long.BYTES;
        if (value instanceof Double) return 1 + Double.BYTES;
        if (value instanceof Integer) return 1 + Integer.BYTES;
        if (value instanceof Float) return 1 + Float.BYTES;
        if (value instanceof Boolean) return 2;
        if (value instanceof Short) return 1 + Short.BYTES;
        if (value instanceof Byte) return 2;
        throw new IllegalArgumentException("Cannot store value of type " + value.getClass().getName());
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
