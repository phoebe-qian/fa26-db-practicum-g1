package dbms.storage;

import dbms.data.Column;
import dbms.data.Database;
import dbms.data.ColumnType;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Table;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.CostBasedPlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Reads heap pages back as slots. A SELECT round trip is not what these checks prove. */
class SlottedPageTest {
    private static final int PAGE = PageStore.PAGE_SIZE;
    private static final int HEADER = PageHeader.SIZE;
    private static final int HEAP = 1;
    private static final int OVERFLOW = 2;
    private static final long NO_PAGE = -1L;
    private static final int OVERFLOW_DATA = HEADER + Integer.BYTES + Long.BYTES;
    /** One slot directory on an otherwise empty page. */
    private static final int MAX_ROW = PAGE - HEADER - 8 - 8;

    @TempDir Path directory;

    @Test void eachSlotIsOneCompleteRow() throws IOException {
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < 241; i++) rows.add(new Row(List.of((long) i)));
        Table table = new Table(List.of(new Column("id", ColumnType.INTEGER)), rows);
        List<byte[]> pages = storedPages(table);
        List<byte[]> slots = new ArrayList<>();
        boolean overflow = false;
        for (byte[] page : pages) {
            int kind = kind(page);
            if (kind == OVERFLOW) {
                overflow = true;
                continue;
            }
            assertFalse(overflow, "heap pages come before overflow pages");
            assertEquals(HEAP, kind);
            List<byte[]> pageSlots = slotsOf(page);
            if (slots.isEmpty()) {
                assertEquals(240, pageSlots.size());
                Slot last = directory(page).get(pageSlots.size() - 1);
                assertEquals(PAGE, last.offset() + last.length());
            } else {
                assertEquals(1, pageSlots.size());
            }
            slots.addAll(pageSlots);
        }
        assertEquals(rows.size(), slots.size());
        for (int i = 0; i < rows.size(); i++) {
            assertEquals(1 + Long.BYTES, slots.get(i).length);
            assertEquals(0, slots.get(i)[0]);
            List<Field> fields = decode(slots.get(i), pages, table.schema());
            assertEquals(1, fields.size());
            assertFalse(fields.get(0).pointer());
            assertEquals(List.of((long) i), values(fields));
        }
    }

    @Test void rowThatWouldCrossAPageBoundaryIsOneSlot() throws IOException {
        // 3000 encoded bytes. The old 4088-byte payload would start the second row with 1088 bytes left.
        String text = "x".repeat(2995);
        assertEquals(3000, inlineText(text).length);
        assertTrue(3000 <= MAX_ROW);
        assertTrue(4088 - 3000 < 3000);
        Table table = new Table(List.of(new Column("text", ColumnType.TEXT)),
                List.of(new Row(List.of(text)), new Row(List.of(text + "y"))));
        List<byte[]> pages = storedPages(table);
        assertEquals(2, pages.size());
        for (int i = 0; i < pages.size(); i++) {
            assertEquals(HEAP, kind(pages.get(i)));
            List<Slot> slots = directory(pages.get(i));
            assertEquals(1, slots.size());
            Slot slot = slots.get(0);
            assertTrue(slot.offset() >= HEADER + 8 + 8);
            assertTrue(slot.offset() + slot.length() <= PAGE);
            byte[] expected = inlineText(i == 0 ? text : text + "y");
            assertArrayEquals(expected, Arrays.copyOfRange(pages.get(i), slot.offset(), slot.offset() + slot.length()));
        }
    }

    @Test void largeTextIsAPointerAndSelectReturnsIt() throws IOException {
        String text = "hello \u4e16\u754c \ud83d\ude00".repeat(2000);
        assertTrue(text.getBytes(StandardCharsets.UTF_8).length > PAGE);
        Table expected = new Table(
                List.of(new Column("text", ColumnType.TEXT), new Column("n", ColumnType.INTEGER),
                        new Column("d", ColumnType.DOUBLE)),
                List.of(new Row(List.of(text, 42L, 3.5)),
                        new Row(List.of("", NullValue.INSTANCE, Double.NaN)),
                        new Row(List.of("short", 7L, -0.0))));
        Path file = directory.resolve("wide.db");
        try (var db = new Database(new FilePageStore(file), 1)) {
            db.addTable("data", expected);
            assertEquals(expected, run(db, "SELECT * FROM data"));
        }
        List<byte[]> pages = allPages(file);
        List<byte[]> slots = heapSlots(pages);
        assertEquals(3, slots.size());
        assertEquals(1 + Integer.BYTES + Long.BYTES + Integer.BYTES
                + Long.BYTES + Double.BYTES, slots.get(0).length);
        assertEquals(-1, ByteBuffer.wrap(slots.get(0)).getInt(1));

        assertEquals(2, slots.get(1)[0]);
        assertEquals(1 + Integer.BYTES + Double.BYTES, slots.get(1).length);
        List<Field> wide = decode(slots.get(0), pages, expected.schema());
        assertTrue(wide.get(0).pointer());
        assertFalse(wide.get(1).pointer());
        assertFalse(wide.get(2).pointer());
        assertEquals(text, wide.get(0).value());
        assertEquals(42L, wide.get(1).value());
        assertEquals(3.5, (Double) wide.get(2).value(), 0.0);
        assertTrue(slots.get(0).length < text.getBytes(StandardCharsets.UTF_8).length);
        List<Field> blank = decode(slots.get(1), pages, expected.schema());
        assertEquals("", blank.get(0).value());
        assertEquals(NullValue.INSTANCE, blank.get(1).value());
        assertEquals(Double.doubleToRawLongBits(Double.NaN),
                Double.doubleToRawLongBits((Double) blank.get(2).value()));
        List<Field> shortRow = decode(slots.get(2), pages, expected.schema());
        assertEquals(List.of("short", 7L), List.of(shortRow.get(0).value(), shortRow.get(1).value()));
        assertEquals(Double.doubleToRawLongBits(-0.0),
                Double.doubleToRawLongBits((Double) shortRow.get(2).value()));
    }

    @Test void largestOfSeveralTextsIsAPointer() throws IOException {
        String big = "b".repeat(1800);
        String mid = "m".repeat(1600);
        String small = "s".repeat(1400);
        assertTrue(inlineText(big).length <= MAX_ROW);
        assertTrue(inlineText(mid).length <= MAX_ROW);
        assertTrue(inlineText(small).length <= MAX_ROW);
        assertTrue(inlineText(big).length + inlineText(mid).length + inlineText(small).length > MAX_ROW);
        Table table = new Table(
                List.of(new Column("big", ColumnType.TEXT), new Column("mid", ColumnType.TEXT),
                        new Column("small", ColumnType.TEXT)),
                List.of(new Row(List.of(big, mid, small))));
        Path file = directory.resolve("texts.db");
        ReferenceWritten written = write(file, table);
        assertEquals(table, written.storageRead);
        List<byte[]> slots = heapSlots(written.pages);
        assertEquals(1, slots.size());
        List<Field> fields = decode(slots.get(0), written.pages, table.schema());
        assertTrue(fields.get(0).pointer());
        assertFalse(fields.get(1).pointer());
        assertFalse(fields.get(2).pointer());
        assertEquals(List.of(big, mid, small), values(fields));
    }

    @Test void numbersOnlyRowThatCannotFitLeavesStoredRows() throws IOException {
        Table stored = new Table(List.of(new Column("id", ColumnType.INTEGER)),
                List.of(new Row(List.of(1L)), new Row(List.of(2L))));
        List<Column> wide = new ArrayList<>();
        List<Object> numbers = new ArrayList<>();
        for (int i = 0; i < 512; i++) {
            wide.add(new Column("c" + i, ColumnType.INTEGER));
            numbers.add((long) i);
        }
        assertTrue((wide.size() + 7) / 8 + wide.size() * Long.BYTES > MAX_ROW);
        Table unfit = new Table(wide, List.of(new Row(numbers)));
        Path file = directory.resolve("numbers.db");
        try (var storage = new TablePages(new FilePageStore(file), 2)) {
            var kept = storage.write(stored);
            long size = Files.size(file);
            assertThrows(IllegalArgumentException.class, () -> storage.write(unfit));
            assertEquals(size, Files.size(file));
            assertEquals(stored, storage.read(kept));
        }
        Path databaseFile = directory.resolve("numbers-db.db");
        try (var db = new Database(new FilePageStore(databaseFile), 2)) {
            db.addTable("nums", stored);
            assertThrows(IllegalArgumentException.class, () -> db.replaceTable("nums", unfit));
            assertEquals(stored, db.table("nums"));
        }
    }

    @Test void rollbackReclaimsOverflowPages() throws IOException {
        Table original = new Table(List.of(new Column("text", ColumnType.TEXT)),
                List.of(new Row(List.of("kept"))));
        String huge = "h".repeat(5000);
        assertTrue(huge.getBytes(StandardCharsets.UTF_8).length > MAX_ROW - 5);
        Table replacement = new Table(original.schema(), List.of(new Row(List.of(huge))));
        Path file = directory.resolve("rollback.db");
        try (var db = new Database(new FilePageStore(file), 1)) {
            db.addTable("t", original);
            run(db, "BEGIN");
            db.replaceTable("t", replacement);
            long grown = Files.size(file);
            assertTrue(grown > PAGE);
            assertEquals(replacement, run(db, "SELECT * FROM t"));
            run(db, "ROLLBACK");
            assertEquals(original, db.table("t"));
            assertEquals(original, run(db, "SELECT * FROM t"));
            db.replaceTable("t", replacement);
            assertEquals(grown, Files.size(file));
            assertEquals(replacement, db.table("t"));
        }
    }

    @Test void emptyTableUsesNoPages() throws IOException {
        Table empty = new Table(List.of(new Column("id", ColumnType.INTEGER)), List.of());
        Path file = directory.resolve("empty.db");
        try (var storage = new TablePages(new FilePageStore(file), 1)) {
            var reference = storage.write(empty);
            assertTrue(reference.pages().isEmpty());
            assertEquals(empty, storage.read(reference));
            assertEquals(0, Files.size(file));
        }
    }

    @Test void nullBitmapUsesMinimumBytesAndIntegersUseEightBytes() throws IOException {
        List<Column> schema = new ArrayList<>();
        schema.add(new Column("id", ColumnType.INTEGER));
        schema.add(new Column("name", ColumnType.TEXT));
        schema.add(new Column("score", ColumnType.DOUBLE));
        for (int i = 3; i < 9; i++) {
            schema.add(new Column("c" + i, ColumnType.INTEGER));
        }

        List<Object> values = new ArrayList<>(List.of(7, NullValue.INSTANCE, 3.5));
        while (values.size() < schema.size()) values.add(NullValue.INSTANCE);

        Table table = new Table(schema, List.of(new Row(values)));
        ReferenceWritten written = write(directory.resolve("bitmap.db"), table);
        List<byte[]> slots = heapSlots(written.pages);

        assertEquals(1, slots.size());
        byte[] expected = ByteBuffer.allocate(2 + Long.BYTES + Double.BYTES)
                .put((byte) 0xfa)
                .put((byte) 0x01)
                .putLong(7L)
                .putDouble(3.5)
                .array();

        assertArrayEquals(expected, slots.get(0));

        values.set(0, 7L);
        assertEquals(List.of(new Row(values)), written.storageRead.rows());
    }

    @Test void mismatchedColumnTypesLeavePreviousVersionIntact() throws IOException {
        List<Column> schema = List.of(
                new Column("id", ColumnType.INTEGER),
                new Column("score", ColumnType.DOUBLE),
                new Column("name", ColumnType.TEXT));
        Row valid = new Row(List.of(1L, 2.5, "Ada"));
        Table original = new Table(schema, List.of(valid));

        List<Row> invalid = List.of(
                new Row(List.of(1.5, 2.5, "Ada")),
                new Row(List.of(1L, "wrong", "Ada")),
                new Row(List.of(1L, 2.5, true)));

        Path file = directory.resolve("invalid.db");
        try (var storage = new TablePages(new FilePageStore(file), 1)) {
            var kept = storage.write(original);
            long size = Files.size(file);
            for (Row row : invalid) {
                Table replacement = new Table(schema, List.of(valid, row));
                assertThrows(IllegalArgumentException.class, () -> storage.write(replacement));
                assertEquals(size, Files.size(file));
                assertEquals(original, storage.read(kept));
            }
        }

        try (var db = Database.temporary(1)) {
            db.addTable("people", original);
            for (Row row : invalid) {
                Table replacement = new Table(schema, List.of(valid, row));
                assertThrows(IllegalArgumentException.class, () -> db.replaceTable("people", replacement));
                assertEquals(original, db.table("people"));
            }
        }
    }

    private static Table run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(new CostBasedPlanner().plan(ast, database), database);
    }

    private TablePages.Reference writeReference(Path file, Table table) throws IOException {
        try (var storage = new TablePages(new FilePageStore(file), 1)) {
            return storage.write(table);
        }
    }

    private List<byte[]> storedPages(Table table) throws IOException {
        Path file = directory.resolve("slots-" + table.rows().size() + ".db");
        var reference = writeReference(file, table);
        return pages(file, reference.pages());
    }

    private ReferenceWritten write(Path file, Table table) throws IOException {
        TablePages.Reference reference;
        Table read;
        try (var storage = new TablePages(new FilePageStore(file), 1)) {
            reference = storage.write(table);
            read = storage.read(reference);
        }
        return new ReferenceWritten(read, pages(file, reference.pages()));
    }

    private static List<byte[]> pages(Path file, List<Long> ids) throws IOException {
        try (var store = new FilePageStore(file)) {
            List<byte[]> pages = new ArrayList<>();
            for (long id : ids) pages.add(store.readPage(id));
            return pages;
        }
    }

    private static List<byte[]> allPages(Path file) throws IOException {
        int count = Math.toIntExact(Files.size(file) / PAGE);
        List<Long> ids = new ArrayList<>();
        for (long i = 0; i < count; i++) ids.add(i);
        return pages(file, ids);
    }

    private static int kind(byte[] page) throws IOException {
        PageHeader.verify(page);
        return ByteBuffer.wrap(page).getInt(HEADER);
    }

    private static List<byte[]> heapSlots(List<byte[]> pages) throws IOException {
        List<byte[]> slots = new ArrayList<>();
        boolean overflow = false;
        for (byte[] page : pages) {
            int kind = kind(page);
            if (kind == OVERFLOW) {
                overflow = true;
                continue;
            }
            assertFalse(overflow, "heap pages come before overflow pages");
            assertEquals(HEAP, kind);
            for (Slot slot : directory(page)) {
                assertTrue(slot.offset() + slot.length() <= PAGE);
                slots.add(Arrays.copyOfRange(page, slot.offset(), slot.offset() + slot.length()));
            }
        }
        return slots;
    }

    /** Slot offsets are big-endian and the row bytes are packed immediately after the directory. */
    private static List<Slot> directory(byte[] page) throws IOException {
        assertEquals(HEAP, kind(page));
        ByteBuffer buffer = ByteBuffer.wrap(page);
        buffer.position(HEADER + Integer.BYTES);
        int count = buffer.getInt();
        assertTrue(count > 0);
        int packed = HEADER + 8 + count * 8;
        assertTrue(packed <= PAGE);
        List<Slot> slots = new ArrayList<>();
        int cursor = packed;
        for (int i = 0; i < count; i++) {
            int offset = buffer.getInt();
            int length = buffer.getInt();
            assertEquals(cursor, offset);
            assertTrue(length >= 0 && (long) offset + length <= PAGE);
            slots.add(new Slot(offset, length));
            cursor += length;
        }
        return slots;
    }

    private static List<byte[]> slotsOf(byte[] page) throws IOException {
        List<byte[]> slots = new ArrayList<>();
        for (Slot slot : directory(page)) {
            slots.add(Arrays.copyOfRange(page, slot.offset(), slot.offset() + slot.length()));
        }
        return slots;
    }

    private static List<Field> decode(byte[] slot, List<byte[]> pages, List<Column> schema) throws IOException {
        try (var input = new DataInputStream(new ByteArrayInputStream(slot))) {
            byte[] bitmap = new byte[(schema.size() + 7) / 8];
            input.readFully(bitmap);
            List<Field> fields = new ArrayList<>();
            for (int i = 0; i < schema.size(); i++) {
                if ((bitmap[i / 8] & (1 << (i % 8))) != 0) {
                    fields.add(new Field(NullValue.INSTANCE, false));
                } else {
                    fields.add(readField(input, pages, schema.get(i).type()));
                }
            }
            assertEquals(0, input.available(), "slot is more than one row");
            return fields;
        }
    }

    private static Field readField(DataInputStream input, List<byte[]> pages, ColumnType type) throws IOException {
        return switch (type) {
            case INTEGER -> new Field(input.readLong(), false);
            case DOUBLE -> new Field(input.readDouble(), false);
            case TEXT -> {
                int length = input.readInt();
                if (length == -1) {
                    long first = input.readLong();
                    int total = input.readInt();
                    assertTrue(total >= 0);
                    yield new Field(new String(overflow(pages, first, total), StandardCharsets.UTF_8), true);
                }
                assertTrue(length >= 0 && length <= input.available());
                yield new Field(new String(input.readNBytes(length), StandardCharsets.UTF_8), false);
            }
        };
    }

    private static byte[] overflow(List<byte[]> pages, long first, int length) throws IOException {
        byte[] out = new byte[length];
        int filled = 0;
        long id = first;
        while (true) {
            assertTrue(id >= 0 && id < pages.size());
            byte[] page = pages.get((int) id);
            assertEquals(OVERFLOW, kind(page));
            ByteBuffer buffer = ByteBuffer.wrap(page);
            buffer.position(HEADER);
            assertEquals(OVERFLOW, buffer.getInt());
            long next = buffer.getLong();
            int chunk = Math.min(PAGE - OVERFLOW_DATA, length - filled);
            buffer.get(out, filled, chunk);
            filled += chunk;
            if (filled == length) {
                assertEquals(NO_PAGE, next);
                return out;
            }
            id = next;
        }
    }

    private static byte[] inlineText(String text) throws IOException {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            output.writeByte(0);
            output.writeInt(utf8.length);
            output.write(utf8);
        }
        return bytes.toByteArray();
    }

    private static List<Object> values(List<Field> fields) {
        return fields.stream().map(Field::value).toList();
    }

    private record Slot(int offset, int length) {}

    private record Field(Object value, boolean pointer) {}

    private record ReferenceWritten(Table storageRead, List<byte[]> pages) {}
}
