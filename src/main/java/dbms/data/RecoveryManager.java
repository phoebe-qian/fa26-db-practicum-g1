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
import java.nio.file.StandardCopyOption;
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
 * A redo-only write-ahead log on disk. Each entry names the pages of the tables it changed. Those pages are flushed
 * before the entry is appended, and the append reaches disk before the database installs the change. Uncommitted
 * work is never written, so recovery only replays entries and has nothing to undo.
 */
final class RecoveryManager {
    /** The transaction id of an entry for a single change made outside any transaction. */
    static final long NO_TRANSACTION = 0;

    private static final byte[] MAGIC = "DBRLOG2\n".getBytes(StandardCharsets.US_ASCII);
    /** An entry's frame: its payload size (int) and the payload's CRC-32 (long). */
    private static final int FRAME_BYTES = Integer.BYTES + Long.BYTES;

    /** Set by the checkpoint-failure test. The side file is written and the live log is left untouched. */
    static volatile boolean failBeforeReplace;

    /** One changed table: its schema, its row count, and its pages, heap pages first and then overflow pages. */
    record TableImage(String name, List<Column> schema, int rowCount, List<Long> pages) {
        TableImage {
            schema = List.copyOf(schema);
            pages = List.copyOf(pages);
        }
    }

    /**
     * One durable change. A checkpoint replaces every earlier entry: it names every committed table, every index,
     * the constraints, the commit records, and the transaction counter.
     */
    record Entry(long transactionId, List<String> changes, List<TableImage> tables,
                 Collection<IndexDefinition> indexes, Map<String, TableConstraints> constraints,
                 boolean checkpoint, long transactionCounter, List<CommitRecord> history) {
        Entry {
            changes = List.copyOf(changes);
            tables = List.copyOf(tables);
            indexes = List.copyOf(indexes);
            constraints = Map.copyOf(constraints);
            history = List.copyOf(history);
        }

        Entry(long transactionId, List<String> changes, List<TableImage> tables,
              Collection<IndexDefinition> indexes, Map<String, TableConstraints> constraints) {
            this(transactionId, changes, tables, indexes, constraints, false, 0, List.of());
        }
    }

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

    /**
     * Replaces the log with one checkpoint entry. The new log is forced to a side file first. A crash before the
     * replacement leaves the previous log, and every commit it acknowledged, in place.
     */
    void checkpoint(Entry entry) throws IOException {
        if (!entry.checkpoint()) throw new IllegalArgumentException("Checkpoint entry required");
        byte[] payload = encode(entry);
        Path side = path.resolveSibling(path.getFileName().toString() + ".checkpoint");
        writeComplete(side, payload);
        if (failBeforeReplace) {
            failBeforeReplace = false;
            throw new IOException("Checkpoint stopped before replacing " + path);
        }
        Files.move(side, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        length = MAGIC.length + FRAME_BYTES + payload.length;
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

    /** Writes a finished log and forces it. The caller replaces the live log only after this returns. */
    private static void writeComplete(Path side, byte[] payload) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(MAGIC.length + FRAME_BYTES + payload.length);
        bytes.put(MAGIC).putInt(payload.length).putLong(crc(payload)).put(payload).flip();
        try (FileChannel channel = FileChannel.open(side, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            while (bytes.hasRemaining()) {
                if (channel.write(bytes) == 0) throw new IOException("Checkpoint write made no progress");
            }
            channel.force(true);
        }
    }

    /** The CRC-32 of {@code bytes}. */
    private static long crc(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    /** The entry as bytes. */
    private static byte[] encode(Entry entry) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeLong(entry.transactionId());
            out.writeInt(entry.changes().size());
            for (String change : entry.changes()) writeText(out, change);
            out.writeInt(entry.tables().size());
            for (TableImage table : entry.tables()) writeTable(out, table);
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
            out.writeBoolean(entry.checkpoint());
            if (entry.checkpoint()) {
                out.writeLong(entry.transactionCounter());
                out.writeInt(entry.history().size());
                for (CommitRecord record : entry.history()) {
                    out.writeLong(record.transactionId());
                    out.writeInt(record.changes().size());
                    for (String change : record.changes()) writeText(out, change);
                }
            }
            // Append nullability only when needed, so existing recovery entries remain readable.
            var required = entry.constraints().entrySet().stream()
                    .filter(definition -> !definition.getValue().notNull().isEmpty()).toList();
            if (!required.isEmpty()) {
                out.writeInt(required.size());
                for (var definition : required) {
                    writeText(out, definition.getKey());
                    writeColumns(out, definition.getValue().notNull());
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
        List<TableImage> tables = new ArrayList<>();
        for (int i = in.readInt(); i > 0; i--) tables.add(readTable(in));
        List<IndexDefinition> indexes = new ArrayList<>();
        for (int i = in.readInt(); i > 0; i--) {
            indexes.add(new IndexDefinition(readText(in), readText(in), readText(in), in.readBoolean()));
        }
        Map<String, TableConstraints> constraints = new LinkedHashMap<>();
        for (int i = in.readInt(); i > 0; i--) {
            String table = readText(in);
            List<String> primary = readColumns(in);
            List<TableConstraints.ForeignKey> foreign = new ArrayList<>();
            for (int j = in.readInt(); j > 0; j--) {
                foreign.add(new TableConstraints.ForeignKey(readColumns(in), readText(in), readColumns(in)));
            }
            constraints.put(table, new TableConstraints(primary, foreign));
        }
        boolean checkpoint = in.readBoolean();
        long counter = 0;
        List<CommitRecord> history = List.of();
        if (checkpoint) {
            counter = in.readLong();
            history = new ArrayList<>();
            for (int i = in.readInt(); i > 0; i--) {
                long id = in.readLong();
                List<String> recordChanges = new ArrayList<>();
                for (int c = in.readInt(); c > 0; c--) recordChanges.add(readText(in));
                history.add(new CommitRecord(id, recordChanges));
            }
        }
        if (in.available() > 0) {
            int count = in.readInt();
            if (count <= 0 || count > constraints.size()) throw new IOException("Invalid NOT NULL definitions");
            for (int i = 0; i < count; i++) {
                String table = readText(in);
                TableConstraints definition = constraints.get(table);
                List<String> notNull = readColumns(in);
                if (definition == null || !definition.notNull().isEmpty() || notNull.isEmpty()) {
                    throw new IOException("Invalid NOT NULL definition for " + table);
                }
                constraints.put(table, new TableConstraints(definition.primaryKey(), definition.foreignKeys(), notNull));
            }
        }
        if (in.read() != -1) throw new IOException("Recovery entry has trailing bytes");
        return new Entry(transactionId, changes, tables, indexes, constraints, checkpoint, counter, history);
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

    /** Writes a table's name, schema, row count, and page list. The rows stay in the page file. */
    private static void writeTable(DataOutputStream out, TableImage table) throws IOException {
        writeText(out, table.name());
        out.writeInt(table.schema().size());
        for (Column column : table.schema()) {
            writeText(out, column.name());
            writeText(out, column.type().name());
        }
        out.writeInt(table.rowCount());
        out.writeInt(table.pages().size());
        for (long page : table.pages()) out.writeLong(page);
    }

    /** Reads back what {@link #writeTable} wrote. */
    private static TableImage readTable(DataInputStream in) throws IOException {
        String name = readText(in);
        int width = in.readInt();
        if (width < 0) throw new IOException("Negative schema width in recovery log");
        List<Column> schema = new ArrayList<>();
        for (int i = 0; i < width; i++) schema.add(new Column(readText(in), ColumnType.valueOf(readText(in))));
        int rowCount = in.readInt();
        int pageCount = in.readInt();
        if (rowCount < 0 || pageCount < 0) throw new IOException("Negative page list in recovery log");
        List<Long> pages = new ArrayList<>(pageCount);
        for (int i = 0; i < pageCount; i++) pages.add(in.readLong());
        return new TableImage(name, schema, rowCount, pages);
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
