package dbms.storage;

import dbms.data.Column;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Table;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Immutable table versions encoded across cached pages. Metadata lives in the session's catalog.
 * Rows may span pages. Superseded versions are recycled only after the catalog releases them.
 * This adapter materializes tables for the existing evaluator; it is not a streaming executor.
 */
public final class TablePages implements AutoCloseable {
    public record Reference(List<Column> schema, int rowCount, int byteLength, List<Long> pages) {
        public Reference {
            schema = List.copyOf(schema);
            pages = List.copyOf(pages);
        }
    }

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
        // Encode before changing any pages: unsupported values leave existing versions intact.
        byte[] data = encode(table);
        List<Long> pages = new ArrayList<>();
        try {
            int payload = PageStore.PAGE_SIZE - PageHeader.SIZE;
            for (int offset = 0; offset < data.length;) {
                long id = freePages.isEmpty() ? store.allocatePage() : freePages.removeFirst();
                pages.add(id);
                int count = Math.min(payload, data.length - offset);
                try (var page = pool.fetchPage(id)) {
                    var buffer = page.write();
                    buffer.position(PageHeader.SIZE);
                    buffer.put(data, offset, count);
                    while (buffer.hasRemaining()) buffer.put((byte) 0);
                    PageHeader.stamp(buffer.array());
                }
                offset += count;
            }
        } catch (IOException | RuntimeException e) {
            freePages.addAll(pages);
            throw e;
        }
        Reference reference = new Reference(table.schema(), table.rows().size(), data.length, pages);
        versions.add(reference);
        return reference;
    }

    public Table read(Reference reference) throws IOException {
        requireOpen();
        if (!versions.contains(reference)) throw new IllegalArgumentException("Table version has been released");
        byte[] data = new byte[reference.byteLength()];
        int offset = 0;
        int payload = PageStore.PAGE_SIZE - PageHeader.SIZE;
        for (long id : reference.pages()) {
            int count = Math.min(payload, data.length - offset);
            try (var page = pool.fetchPage(id)) {
                var buffer = page.read();
                buffer.position(PageHeader.SIZE);
                buffer.get(data, offset, count);
            }
            offset += count;
        }
        List<Row> rows = new ArrayList<>(reference.rowCount());
        try (var input = new DataInputStream(new ByteArrayInputStream(data))) {
            for (int r = 0; r < reference.rowCount(); r++) {
                List<Object> values = new ArrayList<>(reference.schema().size());
                for (int c = 0; c < reference.schema().size(); c++) values.add(readValue(input));
                rows.add(new Row(values));
            }
            if (input.available() != 0) throw new IOException("Unexpected bytes after table rows");
        }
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

    private static byte[] encode(Table table) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            for (Row row : table.rows()) {
                for (Object value : row.values()) {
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
            }
        }
        return bytes.toByteArray();
    }

    private static Object readValue(DataInputStream input) throws IOException {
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
            default -> throw new IOException("Unknown stored value type");
        };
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
}
