package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.CostBasedPlanner;
import dbms.planner.plan.IndexScanPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ProjectPlan;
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
                            new Row(List.of("short", 7, -0.0))));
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

    /** An equality lookup reads the one heap page that holds the row, then leaves the pool unpinned. */
    @Test void equalityLookupMissesFewerHeapPagesThanAFullScan() throws IOException {
        Path file = directory.resolve("index-lookup.db");
        try (var db = new Database(new FilePageStore(file), 1)) {
            List<Row> rows = new ArrayList<>();
            for (long i = 0; i < 500; i++) rows.add(new Row(List.of(i)));
            db.addTable("data", new Table(List.of(new Column("id", ColumnType.INTEGER)), rows));
            run(db, "CREATE INDEX id_idx ON data (id)");
            long heapPages = Files.size(file) / PageStore.PAGE_SIZE;
            assertTrue(heapPages > 1);

            Plan lookup = new CostBasedPlanner().plan(
                    new JSqlParserAdapter().parse("SELECT id FROM data WHERE id = 250"), db);
            Plan scan = new CostBasedPlanner().plan(
                    new JSqlParserAdapter().parse("SELECT id FROM data"), db);
            assertInstanceOf(ProjectPlan.class, lookup);
            assertInstanceOf(IndexScanPlan.class, ((ProjectPlan) lookup).input());

            db.addTable("pad", new Table(List.of(new Column("id", ColumnType.INTEGER)),
                    List.of(new Row(List.of(0L)))));
            var beforeLookup = db.bufferStatistics().orElseThrow();
            Table found = new SimpleEvaluator().evaluate(lookup, db);
            var afterLookup = db.bufferStatistics().orElseThrow();
            assertEquals(List.of(new Row(List.of(250L))), found.rows());
            assertEquals(0, afterLookup.pinnedPages());

            var beforeScan = db.bufferStatistics().orElseThrow();
            Table scanned = new SimpleEvaluator().evaluate(scan, db);
            var afterScan = db.bufferStatistics().orElseThrow();
            assertEquals(500, scanned.rows().size());
            assertEquals(0, afterScan.pinnedPages());
            long lookupMisses = afterLookup.misses() - beforeLookup.misses();
            long scanMisses = afterScan.misses() - beforeScan.misses();
            assertTrue(lookupMisses < scanMisses,
                    "lookup misses " + lookupMisses + ", scan misses " + scanMisses);
        }
    }

    /** ROLLBACK rebuilds page-and-slot addresses from the restored heap pages. */
    @Test void lookupAfterRollbackFindsTheRestoredRow() throws IOException {
        try (var db = Database.temporary(1)) {
            List<Row> rows = new ArrayList<>();
            for (long i = 0; i < 200; i++) rows.add(new Row(List.of(i, "row-" + i)));
            db.addTable("data", new Table(
                    List.of(new Column("id", ColumnType.INTEGER), new Column("note", ColumnType.TEXT)), rows));
            run(db, "CREATE INDEX id_idx ON data (id)");
            run(db, "BEGIN");
            run(db, "DELETE FROM data WHERE id = 50");
            run(db, "INSERT INTO data VALUES (50, 'replacement')");
            run(db, "ROLLBACK");
            assertEquals(List.of(new Row(List.of("row-50"))),
                    run(db, "SELECT note FROM data WHERE id = 50").rows());
            assertEquals(0, db.bufferStatistics().orElseThrow().pinnedPages());
        }
    }

    /** A lookup decodes the overflow chain for the indexed slot and returns the whole text. */
    @Test void indexLookupReturnsAnOverflowTextWhole() throws IOException {
        String text = "overflow ".repeat(800);
        assertTrue(text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PageStore.PAGE_SIZE);
        try (var db = Database.temporary(1)) {
            db.addTable("data", new Table(
                    List.of(new Column("id", ColumnType.INTEGER), new Column("note", ColumnType.TEXT)),
                    List.of(new Row(List.of(1L, "short")), new Row(List.of(2L, text)), new Row(List.of(3L, "tail")))));
            run(db, "CREATE INDEX id_idx ON data (id)");
            assertEquals(List.of(new Row(List.of(text))),
                    run(db, "SELECT note FROM data WHERE id = 2").rows());
            assertEquals(0, db.bufferStatistics().orElseThrow().pinnedPages());
        }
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
