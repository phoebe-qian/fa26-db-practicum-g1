package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.JoinType;
import dbms.planner.CostBasedPlanner;
import dbms.planner.plan.IndexScanPlan;
import dbms.planner.plan.JoinMethod;
import dbms.planner.plan.JoinPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.ScanPlan;
import dbms.storage.FilePageStore;
import dbms.storage.PageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** On a page-backed table an index entry is a key, a heap page, and a slot. */
class IndexAddressTest {
    @TempDir Path directory;

    private static Plan plan(Database database, String sql) {
        return new CostBasedPlanner().plan(new JSqlParserAdapter().parse(sql), database);
    }

    private static Table run(Database database, String sql) {
        return new SimpleEvaluator().evaluate(plan(database, sql), database);
    }

    /** A lookup the planner sends through the index, checked so the test cannot pass on a scan. */
    private static Plan lookup(Database database, String sql) {
        Plan plan = plan(database, sql);
        assertInstanceOf(IndexScanPlan.class, assertInstanceOf(ProjectPlan.class, plan).input(), sql);
        return plan;
    }

    private static Table ids(int count) {
        List<Row> rows = new ArrayList<>();
        for (long i = 0; i < count; i++) rows.add(new Row(List.of(i)));
        return new Table(List.of(new Column("id", ColumnType.INTEGER)), rows);
    }

    /** Both plans are made first, because planning reads the table to price it. */
    @Test void equalityLookupMissesFewerHeapPagesThanAScanAndUnpins() throws IOException {
        Path file = directory.resolve("lookup.db");
        try (var db = new Database(new FilePageStore(file), 1)) {
            db.addTable("data", ids(2000));
            long heapPages = Files.size(file) / PageStore.PAGE_SIZE;
            assertTrue(heapPages > 2);
            run(db, "CREATE INDEX id_idx ON data (id)");
            Plan lookup = lookup(db, "SELECT id FROM data WHERE id = 1000");
            Plan scan = plan(db, "SELECT id FROM data");

            var start = db.bufferStatistics().orElseThrow();
            Table found = new SimpleEvaluator().evaluate(lookup, db);
            var afterLookup = db.bufferStatistics().orElseThrow();
            new SimpleEvaluator().evaluate(scan, db);
            var afterScan = db.bufferStatistics().orElseThrow();

            assertEquals(List.of(new Row(List.of(1000L))), found.rows());
            long lookupMisses = afterLookup.misses() - start.misses();
            long scanMisses = afterScan.misses() - afterLookup.misses();
            assertTrue(lookupMisses <= 1, "lookup missed " + lookupMisses + " pages");
            assertTrue(lookupMisses < scanMisses, lookupMisses + " lookup misses, " + scanMisses + " scan misses");
            assertEquals(0, afterLookup.pinnedPages());
            assertEquals(0, afterScan.pinnedPages());
        }
    }

    /** The write inside the transaction moves the row. ROLLBACK walks the restored pages and finds it where it was. */
    @Test void rollbackRebuildsTheSameAddressAndTheLookupFindsTheRow() throws IOException {
        try (var db = Database.temporary(1)) {
            db.addTable("data", ids(2000));
            run(db, "CREATE UNIQUE INDEX id_idx ON data (id)");
            List<RowAddress> before = db.index("data", "id").orElseThrow().range(1500L, true, 1500L, true);
            assertEquals(1, before.size());
            assertNotEquals(RowAddress.NO_PAGE, before.get(0).page());

            run(db, "BEGIN");
            run(db, "DELETE FROM data WHERE id < 1000");
            assertNotEquals(before, db.index("data", "id").orElseThrow().range(1500L, true, 1500L, true));
            run(db, "ROLLBACK");

            assertEquals(before, db.index("data", "id").orElseThrow().range(1500L, true, 1500L, true));
            assertEquals(List.of(new Row(List.of(1500L))),
                    new SimpleEvaluator().evaluate(lookup(db, "SELECT id FROM data WHERE id = 1500"), db).rows());
            assertEquals(0, db.bufferStatistics().orElseThrow().pinnedPages());
        }
    }

    /** The heap page is unpinned before the overflow pages are read, so one frame is enough. */
    @Test void lookupReturnsAnOverflowTextWhole() throws IOException {
        String text = "overflow ".repeat(800);
        assertTrue(text.getBytes(StandardCharsets.UTF_8).length > PageStore.PAGE_SIZE);
        List<Row> rows = new ArrayList<>();
        for (long i = 0; i < 500; i++) rows.add(new Row(List.of(i, i == 250 ? text : "short")));
        try (var db = Database.temporary(1)) {
            db.addTable("data", new Table(
                    List.of(new Column("id", ColumnType.INTEGER), new Column("note", ColumnType.TEXT)), rows));
            run(db, "CREATE INDEX id_idx ON data (id)");
            assertEquals(List.of(new Row(List.of(text))),
                    new SimpleEvaluator().evaluate(lookup(db, "SELECT note FROM data WHERE id = 250"), db).rows());
            assertEquals(0, db.bufferStatistics().orElseThrow().pinnedPages());
        }
    }

    /** Merge join and index nested loop fetch each row their index names by page and slot. NULL keys are not indexed. */
    @Test void joinsThatReadAnIndexMatchInMemoryExecution() throws IOException {
        List<Row> people = new ArrayList<>();
        for (long i = 0; i < 300; i++) people.add(new Row(List.of(i, "person " + i + " ".repeat(20))));
        people.add(new Row(List.of(NullValue.INSTANCE, "nobody")));
        List<Row> orders = new ArrayList<>();
        for (long i = 0; i < 400; i++) orders.add(new Row(List.of(i % 350, "item " + i)));
        orders.add(new Row(List.of(NullValue.INSTANCE, "loose")));
        Table peopleTable = new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("name", ColumnType.TEXT)), people);
        Table ordersTable = new Table(
                List.of(new Column("person", ColumnType.INTEGER), new Column("item", ColumnType.TEXT)), orders);
        ExpressionAst on = new BinaryExpressionAst(new ColumnAst("people", "id"),
                BinaryOperator.EQUAL, new ColumnAst("orders", "person"));
        try (var memory = new Database(); var buffered = Database.temporary(1)) {
            for (Database db : List.of(memory, buffered)) {
                db.addTable("people", peopleTable);
                db.addTable("orders", ordersTable);
                run(db, "CREATE INDEX people_idx ON people (id)");
                run(db, "CREATE INDEX orders_idx ON orders (person)");
            }
            SimpleEvaluator evaluator = new SimpleEvaluator();
            for (JoinType type : JoinType.values()) {
                for (JoinMethod method : List.of(JoinMethod.MERGE, JoinMethod.INDEX_NESTED_LOOP)) {
                    for (boolean leftFirst : new boolean[] {true, false}) {
                        JoinPlan join = new JoinPlan(new ScanPlan("people"), new ScanPlan("orders"),
                                on, type, method, leftFirst, List.of());
                        String name = type + " " + method + " leftFirst=" + leftFirst;
                        assertEquals(evaluator.evaluate(join, memory), evaluator.evaluate(join, buffered), name);
                        assertEquals(0, buffered.bufferStatistics().orElseThrow().pinnedPages(), name);
                    }
                }
            }
        }
    }
}
