package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.OrderByAst;
import dbms.planner.CostBasedPlanner;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.ScanPlan;
import dbms.planner.plan.SortPlan;
import dbms.storage.FilePageStore;
import dbms.storage.PageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BufferedDatabaseTest {
    @TempDir Path directory;

    private static Table run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(new CostBasedPlanner().plan(ast, database), database);
    }

    private static Table largeTable(String text) {
        List<Row> rows = new ArrayList<>();
        for (long i = 0; i < 150; i++) rows.add(new Row(List.of(i, text)));
        return new Table(List.of(new Column("id", ColumnType.INTEGER), new Column("text", ColumnType.TEXT)), rows);
    }

    @Test void sqlReadsUseCacheAndLeaveNoPinsBehind() throws IOException {
        try (var db = Database.temporary(4)) {
            run(db, "CREATE TABLE people (id INTEGER, name TEXT)");
            run(db, "INSERT INTO people VALUES (1, 'Ada'), (2, 'Lin'), (3, NULL)");
            String sql = "SELECT name FROM people WHERE id <= 2 ORDER BY id";
            var expected = List.of(new Row(List.of("Ada")), new Row(List.of("Lin")));
            assertEquals(expected, run(db, sql).rows());
            var before = db.bufferStatistics().orElseThrow();
            assertEquals(expected, run(db, sql).rows());
            var after = db.bufferStatistics().orElseThrow();
            assertEquals(before.misses(), after.misses());
            assertTrue(after.hits() > before.hits());
            assertEquals(0, after.pinnedPages());
            assertTrue(after.residentPages() <= 4);
        }
    }

    @Test void multiPageRowsUnicodeAndRuntimeTypesRoundTripThroughOneFrame() throws IOException {
        try (var db = Database.temporary(1)) {
            String text = "hello \u4e16\u754c \ud83d\ude00".repeat(2000);
            Table expected = new Table(
                    List.of(new Column("text", ColumnType.TEXT), new Column("n", ColumnType.INTEGER),
                            new Column("d", ColumnType.DOUBLE)),
                    List.of(new Row(List.of(text, 42L, 3.5)),
                            new Row(List.of("", NullValue.INSTANCE, Double.NaN)),
                            new Row(List.of("short", 7L, -0.0))));
            db.addTable("data", expected);
            assertEquals(expected, run(db, "SELECT * FROM data"));
            assertEquals(expected, db.table("data"));
            var stats = db.bufferStatistics().orElseThrow();
            assertTrue(stats.evictions() > 1);
            assertTrue(stats.writes() > 1);
            assertEquals(1, stats.residentPages());
            assertEquals(0, stats.pinnedPages());
        }
    }

    @Test void writesJoinsAggregatesAndIndexesMatchInMemoryExecution() throws IOException {
        try (var memory = new Database(); var buffered = Database.temporary(1)) {
            for (String sql : List.of(
                    "CREATE TABLE people (id INTEGER, name TEXT)",
                    "INSERT INTO people VALUES (1, 'Ada'), (2, 'Lin'), (3, NULL)",
                    "CREATE TABLE orders (person INTEGER, price DOUBLE)",
                    "INSERT INTO orders VALUES (1, 2.5), (1, 3.5), (2, 4.0)",
                    "CREATE INDEX people_idx ON people (id)",
                    "SELECT name FROM people WHERE id = 2",
                    "SELECT name, price FROM people JOIN orders ON people.id = orders.person ORDER BY price",
                    "SELECT person, SUM(price) FROM orders GROUP BY person ORDER BY person",
                    "UPDATE people SET name = 'Bea' WHERE id = 2",
                    "DELETE FROM orders WHERE price = 4.0",
                    "SELECT DISTINCT name FROM people ORDER BY name LIMIT 2",
                    "SELECT * FROM orders")) {
                assertEquals(run(memory, sql), run(buffered, sql), sql);
                assertEquals(0, buffered.bufferStatistics().orElseThrow().pinnedPages());
            }
        }
    }

    @Test void rollbackKeepsSnapshotPagesAndRebuildsIndexesAfterEviction() throws IOException {
        try (var db = Database.temporary(1)) {
            Table original = largeTable("original".repeat(30));
            db.addTable("people", original);
            run(db, "CREATE UNIQUE INDEX id_idx ON people (id)");
            run(db, "BEGIN");
            run(db, "UPDATE people SET text = 'changed' WHERE id = 42");
            run(db, "DELETE FROM people WHERE id < 10");
            run(db, "INSERT INTO people VALUES (200, 'new')");
            run(db, "CREATE TABLE temporary (id INTEGER)");
            run(db, "DROP INDEX id_idx");
            run(db, "ROLLBACK");
            assertEquals(original, db.table("people"));
            assertFalse(db.hasTable("temporary"));
            assertTrue(db.index("people", "id").isPresent());
            assertEquals(List.of(new Row(List.of("original".repeat(30)))),
                    run(db, "SELECT text FROM people WHERE id = 42").rows());
            assertTrue(db.log().isEmpty());
            run(db, "BEGIN");
            run(db, "UPDATE people SET text = 'committed' WHERE id = 42");
            run(db, "COMMIT");
            run(db, "BEGIN");
            run(db, "DELETE FROM people");
            run(db, "ROLLBACK");
            assertEquals(List.of(new Row(List.of("committed"))),
                    run(db, "SELECT text FROM people WHERE id = 42").rows());
            assertEquals(1, db.log().size());
        }
    }

    @Test void restoreAndRepeatedReplacementsRecycleOldPages() throws IOException {
        Path file = directory.resolve("tables.db");
        try (var db = new Database(new FilePageStore(file), 1)) {
            Table original = largeTable("a".repeat(100));
            Table replacement = largeTable("b".repeat(100));
            db.addTable("data", original);
            var launched = db.capture();
            db.replaceTable("data", replacement);
            long size = Files.size(file);
            for (int i = 0; i < 5; i++) db.replaceTable("data", i % 2 == 0 ? original : replacement);
            assertEquals(size, Files.size(file));
            run(db, "CREATE INDEX idx ON data (id)");
            run(db, "BEGIN");
            run(db, "DELETE FROM data");
            db.restore(launched);
            assertEquals(original, db.table("data"));
            assertTrue(db.index("data", "id").isEmpty());
            assertThrows(IllegalArgumentException.class, db::commit);
        }
    }

    @Test void failedPageAllocationLeavesPreviousTableAndIndexUsable() throws IOException {
        var store = new FailingStore(new FilePageStore(directory.resolve("failure.db")));
        try (var db = new Database(store, 1)) {
            Table original = largeTable("a".repeat(100));
            db.addTable("data", original);
            run(db, "CREATE UNIQUE INDEX idx ON data (id)");
            store.allocationsLeft = 1;
            assertThrows(UncheckedIOException.class, () -> db.replaceTable("data", largeTable("b".repeat(100))));
            store.allocationsLeft = Integer.MAX_VALUE;
            assertEquals(original, db.table("data"));
            assertEquals(List.of(new Row(List.of(42L))), run(db, "SELECT id FROM data WHERE id = 42").rows());
            db.replaceTable("data", largeTable("c".repeat(100)));
            assertEquals(0, db.bufferStatistics().orElseThrow().pinnedPages());
        }
        assertTrue(store.closed);
    }

    /** A limit on a scan stops after the first heap page. Planning still reads the table to price it. */
    @Test void limitOnAScanMissesFewerHeapPagesThanTheTableHas() throws IOException {
        Path file = directory.resolve("limit.db");
        try (var db = new Database(new FilePageStore(file), 1)) {
            List<Row> rows = new ArrayList<>();
            for (long i = 0; i < 500; i++) rows.add(new Row(List.of(i)));
            db.addTable("data", new Table(List.of(new Column("id", ColumnType.INTEGER)), rows));
            long heapPages = Files.size(file) / PageStore.PAGE_SIZE;
            assertTrue(heapPages > 1);
            var plan = new CostBasedPlanner().plan(
                    new JSqlParserAdapter().parse("SELECT id FROM data LIMIT 1"), db);
            db.addTable("pad", new Table(List.of(new Column("id", ColumnType.INTEGER)),
                    List.of(new Row(List.of(0L)))));
            var before = db.bufferStatistics().orElseThrow();
            Table result = new SimpleEvaluator().evaluate(plan, db);
            var after = db.bufferStatistics().orElseThrow();
            assertEquals(List.of(new Column("id", ColumnType.INTEGER)), result.schema());
            assertEquals(List.of(new Row(List.of(0L))), result.rows());
            assertEquals(0, after.pinnedPages());
            assertTrue(after.misses() - before.misses() < heapPages);
        }
    }

    @Test void orderByMatchesInMemorySortIncludingOverflowText() throws IOException {
        String text = "overflow ".repeat(800);
        assertTrue(text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PageStore.PAGE_SIZE);
        Table table = new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("note", ColumnType.TEXT)),
                List.of(new Row(List.of(2L, "b")),
                        new Row(List.of(1L, text)),
                        new Row(List.of(2L, "a")),
                        new Row(List.of(NullValue.INSTANCE, "z")),
                        new Row(List.of(3L, "c"))));
        try (var memory = new Database(); var buffered = Database.temporary(1)) {
            memory.addTable("data", table);
            buffered.addTable("data", table);
            for (String sql : List.of(
                    "SELECT * FROM data ORDER BY id",
                    "SELECT * FROM data ORDER BY id DESC, note ASC",
                    "SELECT note FROM data WHERE id >= 2 ORDER BY id")) {
                assertEquals(run(memory, sql), run(buffered, sql), sql);
                assertEquals(0, buffered.bufferStatistics().orElseThrow().pinnedPages());
            }
            var projected = new SortPlan(
                    new ProjectPlan(new ScanPlan("data"), List.of(new ColumnAst("note"))),
                    List.of(new OrderByAst(new ColumnAst("note"), true)));
            assertEquals(new SimpleEvaluator().evaluate(projected, memory),
                    new SimpleEvaluator().evaluate(projected, buffered));
            assertEquals(0, buffered.bufferStatistics().orElseThrow().pinnedPages());
        }
    }

    @Test void orderByWritesTemporaryRunsAndUnpins() throws IOException {
        String text = "overflow ".repeat(800);
        assertTrue(text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PageStore.PAGE_SIZE);
        List<Row> rows = new ArrayList<>();
        for (long i = 0; i < 500; i++) {
            rows.add(new Row(List.of(499 - i, i == 250 ? text : "n" + (i % 3))));
        }
        rows.add(new Row(List.of(NullValue.INSTANCE, "tail")));
        Table table = new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("note", ColumnType.TEXT)), rows);
        Path file = directory.resolve("sort.db");
        try (var memory = new Database(); var buffered = new Database(new FilePageStore(file), 1)) {
            memory.addTable("data", table);
            buffered.addTable("data", table);
            assertTrue(Files.size(file) / PageStore.PAGE_SIZE > 1);
            run(buffered, "SELECT id FROM data");
            var before = buffered.bufferStatistics().orElseThrow();
            assertEquals(0, before.pinnedPages());
            String sql = "SELECT id, note FROM data ORDER BY id";
            Table sorted = run(buffered, sql);
            var after = buffered.bufferStatistics().orElseThrow();
            assertEquals(run(memory, sql), sorted);
            assertTrue(sorted.rows().stream().anyMatch(row -> text.equals(row.values().get(1))));
            assertTrue(after.writes() > before.writes());
            assertEquals(0, after.pinnedPages());
            long size = Files.size(file);
            assertEquals(sorted, run(buffered, sql));
            assertEquals(size, Files.size(file));
            assertEquals(run(memory, "SELECT note FROM data WHERE id >= 2 ORDER BY note"),
                    run(buffered, "SELECT note FROM data WHERE id >= 2 ORDER BY note"));
            assertEquals(0, buffered.bufferStatistics().orElseThrow().pinnedPages());
        }
    }

    @Test void inMemoryDatabaseSortsWithoutAPageFile() {
        Database database = new Database();
        database.addTable("data", new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("note", ColumnType.TEXT)),
                List.of(new Row(List.of(2L, "b")),
                        new Row(List.of(NullValue.INSTANCE, "z")),
                        new Row(List.of(2L, "a")),
                        new Row(List.of(1L, "m")))));
        assertTrue(database.bufferStatistics().isEmpty());
        assertEquals(List.of(
                        new Row(List.of(NullValue.INSTANCE, "z")),
                        new Row(List.of(1L, "m")),
                        new Row(List.of(2L, "a")),
                        new Row(List.of(2L, "b"))),
                run(database, "SELECT * FROM data ORDER BY id, note").rows());
        assertTrue(database.bufferStatistics().isEmpty());
    }

    @Test void whereAndProjectionReturnAnOverflowText() throws IOException {
        String text = "overflow ".repeat(800);
        assertTrue(text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PageStore.PAGE_SIZE);
        Table table = new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("note", ColumnType.TEXT)),
                List.of(new Row(List.of(1L, "short")), new Row(List.of(2L, text)), new Row(List.of(3L, "tail"))));
        try (var memory = new Database(); var buffered = Database.temporary(1)) {
            memory.addTable("data", table);
            buffered.addTable("data", table);
            String sql = "SELECT note FROM data WHERE id >= 2";
            assertEquals(run(memory, sql), run(buffered, sql));
            assertEquals(0, buffered.bufferStatistics().orElseThrow().pinnedPages());
        }
    }

    @Test void integerAndANullThatIsNotLastSelectBack() throws IOException {
        try (var db = Database.temporary(1)) {
            db.addTable("data", new Table(
                    List.of(new Column("n", ColumnType.INTEGER), new Column("missing", ColumnType.INTEGER),
                            new Column("tail", ColumnType.TEXT)),
                    List.of(new Row(List.of(Integer.valueOf(7), NullValue.INSTANCE, "after")))));
            Table selected = run(db, "SELECT * FROM data");
            assertEquals(List.of("n", "missing", "tail"), selected.schema().stream().map(Column::name).toList());
            assertEquals(List.of(7L, NullValue.INSTANCE, "after"), selected.rows().get(0).values());
            assertEquals(0, db.bufferStatistics().orElseThrow().pinnedPages());
        }
    }

    /** The null sits before the overflow text, so the scan must skip that column before the pointer. */
    @Test void overflowTextAfterANullLeavesNothingPinned() throws IOException {
        String text = "overflow ".repeat(800);
        assertTrue(text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PageStore.PAGE_SIZE);
        Table table = new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("gap", ColumnType.INTEGER),
                        new Column("note", ColumnType.TEXT)),
                List.of(new Row(List.of(1L, 0L, "short")),
                        new Row(List.of(2L, NullValue.INSTANCE, text)),
                        new Row(List.of(3L, NullValue.INSTANCE, "tail"))));
        try (var db = Database.temporary(1)) {
            db.addTable("data", table);
            assertEquals(List.of(new Row(List.of(text)), new Row(List.of("tail"))),
                    run(db, "SELECT note FROM data WHERE id >= 2").rows());
            assertEquals(0, db.bufferStatistics().orElseThrow().pinnedPages());
        }
    }

    @Test void replaceTableRejectsAStringInAnIntegerColumn() throws IOException {
        try (var db = Database.temporary(1)) {
            Table stored = new Table(List.of(new Column("id", ColumnType.INTEGER)),
                    List.of(new Row(List.of(1L)), new Row(List.of(2L))));
            db.addTable("nums", stored);
            Table mismatch = new Table(stored.schema(), List.of(new Row(List.of("nope"))));
            assertThrows(IllegalArgumentException.class, () -> db.replaceTable("nums", mismatch));
            assertEquals(stored, db.table("nums"));
            assertEquals(stored.rows(), run(db, "SELECT * FROM nums").rows());
        }
    }

    @Test void emptyTablesAndClosedDatabaseBehaveConsistently() throws IOException {
        var db = Database.temporary(1);
        run(db, "CREATE TABLE empty (id INTEGER)");
        assertTrue(run(db, "SELECT * FROM empty").rows().isEmpty());
        run(db, "INSERT INTO empty VALUES (NULL)");
        assertEquals(List.of(new Row(List.of(NullValue.INSTANCE))), run(db, "SELECT * FROM empty").rows());
        db.close();
        db.close();
        assertThrows(IllegalStateException.class, () -> db.table("empty"));
    }

    private static final class FailingStore implements PageStore {
        private final PageStore delegate;
        private int allocationsLeft = Integer.MAX_VALUE;
        private boolean closed;

        private FailingStore(PageStore delegate) { this.delegate = delegate; }
        @Override public long allocatePage() throws IOException {
            if (allocationsLeft-- == 0) throw new IOException("Allocation failed");
            return delegate.allocatePage();
        }
        @Override public byte[] readPage(long id) throws IOException { return delegate.readPage(id); }
        @Override public void writePage(long id, byte[] data) throws IOException { delegate.writePage(id, data); }
        @Override public void sync() throws IOException { delegate.sync(); }
        @Override public void close() throws IOException { delegate.close(); closed = true; }
    }
}
