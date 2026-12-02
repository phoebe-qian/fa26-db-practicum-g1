package dbms.data;

import dbms.data.Database.IndexDefinition;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.CRC32;

/**
 * A redo-only write-ahead log on disk. Each entry holds the after-image of whatever one committed change touched,
 * and reaches the disk before the database installs that change. Uncommitted work is never written, so recovery
 * only replays entries and has nothing to undo.
 */
final class RecoveryManager {
    /** The transaction id of an entry for a single change made outside any transaction. */
    static final long NO_TRANSACTION = 0;

    private static final byte[] MAGIC = "DBRLOG1\n".getBytes(StandardCharsets.US_ASCII);
    /** An entry's frame: its payload size (int) and the payload's CRC-32 (long). */
    private static final int FRAME_BYTES = Integer.BYTES + Long.BYTES;

    /** One durable change: the tables it touched, every index definition after it, and its commit record's data. */
    record Entry(long transactionId, List<String> changes, Map<String, Table> tables,
                 Collection<IndexDefinition> indexes, Map<String, TableConstraints> constraints) {}

    private final Path path;
    /** The bytes known to be good; anything past this is left over from a torn or failed write. */
    private long length;

    /** A manager for the log at {@code path}. Call {@link #recover} before appending. */
    RecoveryManager(Path path) {
        this.path = path;
    }

    /**
     * Hands each complete entry to {@code apply}, oldest first, creating the log if there is none. A torn entry at
     * the end was never acknowledged, so it is ignored; damage with more data after it is an error, because
     * continuing would discard committed work. A file that is not a recovery log is an error and is left unchanged.
     */
    void recover(Consumer<Entry> apply) throws IOException {
        if (!Files.exists(path) || Files.size(path) == 0) {
            write(ByteBuffer.wrap(MAGIC));
            return;
        }
        try (BufferedInputStream in = new BufferedInputStream(Files.newInputStream(path))) {
            if (!Arrays.equals(in.readNBytes(MAGIC.length), MAGIC)) {
                throw new IOException(path + " is not a recovery log");
            }
            length = MAGIC.length;
            long fileSize = Files.size(path);

            while (true) {
                byte[] frame = in.readNBytes(FRAME_BYTES);
                if (frame.length < FRAME_BYTES) return;

                ByteBuffer fields = ByteBuffer.wrap(frame);
                int size = fields.getInt();
                long checksum = fields.getLong();

                if (size < 0) throw new IOException(path + " is damaged at byte " + length);
                if (size > fileSize - length - FRAME_BYTES) return;

                byte[] payload = in.readNBytes(size);
                if (payload.length < size) return;

                if (crc(payload) != checksum) {
                    if (in.read() == -1) return;
                    throw new IOException(path + " is damaged at byte " + length);
                }

                Entry entry;
                try {
                    entry = decode(payload);
                } catch (IllegalArgumentException failure) {
                    throw new IOException(path + " is damaged at byte " + length, failure);
                }

                apply.accept(entry);
                length += FRAME_BYTES + size;
            }
        }
    }

    /** Writes one entry and forces it to disk. When this returns, the change survives a crash. */
    void append(Entry entry) throws IOException {
        byte[] payload = encode(entry);
        write(ByteBuffer.allocate(FRAME_BYTES + payload.length)
                .putInt(payload.length).putLong(crc(payload)).put(payload).flip());
    }

    /** Replaces whatever follows the good bytes with {@code bytes}, so a failed write cannot hide later entries. */
    private void write(ByteBuffer bytes) throws IOException {
        int size = bytes.remaining();
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            channel.truncate(length);
            channel.position(length);
            while (bytes.hasRemaining()) {
                if (channel.write(bytes) == 0) {
                    throw new IOException("Recovery log write made no progress");
                }
            }
            channel.force(true);
        }
        length += size;
    }

    /** The CRC-32 of {@code bytes}. */
    private static long crc(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    /** The entry as bytes. A row value of an unknown type is an error, so nothing partial reaches the log. */
    private static byte[] encode(Entry entry) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeLong(entry.transactionId());
            out.writeInt(entry.changes().size());
            for (String change : entry.changes()) writeText(out, change);
            out.writeInt(entry.tables().size());
            for (Map.Entry<String, Table> table : entry.tables().entrySet()) {
                writeText(out, table.getKey());
                writeTable(out, table.getValue());
            }
            out.writeInt(entry.indexes().size());
            for (IndexDefinition index : entry.indexes()) {
                writeText(out, index.name());
                writeText(out, index.tableName());
                writeText(out, index.column());
                out.writeBoolean(index.unique());
            }
            out.writeInt(entry.constraints().size());
            for (var definition : entry.constraints().entrySet()) {
                writeText(out, definition.getKey());
                writeColumns(out, definition.getValue().primaryKey());
                out.writeInt(definition.getValue().foreignKeys().size());
                for (var foreign : definition.getValue().foreignKeys()) {
                    writeColumns(out, foreign.columns());
                    writeText(out, foreign.parentTable());
                    writeColumns(out, foreign.parentColumns());
                }
            }
        }
        return bytes.toByteArray();
    }

    /** Reads back what {@link #encode} wrote. */
    private static Entry decode(byte[] payload) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
        long transactionId = in.readLong();
        List<String> changes = new ArrayList<>();
        for (int i = in.readInt(); i > 0; i--) changes.add(readText(in));
        Map<String, Table> tables = new LinkedHashMap<>();
        for (int i = in.readInt(); i > 0; i--) tables.put(readText(in), readTable(in));
        List<IndexDefinition> indexes = new ArrayList<>();
        for (int i = in.readInt(); i > 0; i--) {
            indexes.add(new IndexDefinition(readText(in), readText(in), readText(in), in.readBoolean()));
        }
        // Older entries end after the index definitions.
        Map<String, TableConstraints> constraints = new LinkedHashMap<>();
        if (in.available() > 0) {
            for (int i = in.readInt(); i > 0; i--) {
                String table = readText(in);
                List<String> primary = readColumns(in);
                List<TableConstraints.ForeignKey> foreign = new ArrayList<>();
                for (int j = in.readInt(); j > 0; j--) {
                    foreign.add(new TableConstraints.ForeignKey(readColumns(in), readText(in), readColumns(in)));
                }
                constraints.put(table, new TableConstraints(primary, foreign));
            }
        }
        return new Entry(transactionId, changes, tables, indexes, constraints);
    }

    private static void writeColumns(DataOutputStream out, List<String> columns) throws IOException {
        out.writeInt(columns.size());
        for (String column : columns) writeText(out, column);
    }

    private static List<String> readColumns(DataInputStream in) throws IOException {
        List<String> columns = new ArrayList<>();
        for (int i = in.readInt(); i > 0; i--) columns.add(readText(in));
        return columns;
    }

    /** Writes a table's schema and then its rows. */
    private static void writeTable(DataOutputStream out, Table table) throws IOException {
        out.writeInt(table.schema().size());
        for (Column column : table.schema()) {
            writeText(out, column.name());
            writeText(out, column.type().name());
        }
        out.writeInt(table.rows().size());
        for (Row row : table.rows()) {
            for (Object value : row.values()) writeValue(out, value);
        }
    }

    /** Reads back what {@link #writeTable} wrote. */
    private static Table readTable(DataInputStream in) throws IOException {
        int width = in.readInt();
        List<Column> schema = new ArrayList<>();
        for (int i = 0; i < width; i++) schema.add(new Column(readText(in), ColumnType.valueOf(readText(in))));
        List<Row> rows = new ArrayList<>();
        for (int i = in.readInt(); i > 0; i--) {
            List<Object> values = new ArrayList<>(width);
            for (int column = 0; column < width; column++) values.add(readValue(in));
            rows.add(new Row(values));
        }
        return new Table(schema, rows);
    }

    /** Writes one row value as a type tag and then the value. */
    private static void writeValue(DataOutputStream out, Object value) throws IOException {
        if (NullValue.isNull(value)) {
            out.writeByte('N');
        } else if (value instanceof Long number) {
            out.writeByte('L');
            out.writeLong(number);
        } else if (value instanceof Double number) {
            out.writeByte('D');
            out.writeDouble(number);
        } else if (value instanceof String text) {
            out.writeByte('S');
            writeText(out, text);
        } else if (value instanceof Boolean flag) {
            out.writeByte('B');
            out.writeBoolean(flag);
        } else {
            throw new IllegalArgumentException("Cannot log a value of type " + value.getClass().getName());
        }
    }

    /** Reads back what {@link #writeValue} wrote. */
    private static Object readValue(DataInputStream in) throws IOException {
        byte tag = in.readByte();
        return switch (tag) {
            case 'N' -> NullValue.INSTANCE;
            case 'L' -> in.readLong();
            case 'D' -> in.readDouble();
            case 'S' -> readText(in);
            case 'B' -> in.readBoolean();
            default -> throw new IOException("Unknown value tag in recovery log: " + tag);
        };
    }

    /** Writes UTF-8 text with its length, which unlike writeUTF has no 64 KB limit. */
    private static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    /** Reads back what {@link #writeText} wrote. */
    private static String readText(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0) throw new IOException("Negative text length in recovery log");

        byte[] bytes = new byte[size];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
