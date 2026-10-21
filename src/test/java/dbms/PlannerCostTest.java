package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.AstNode;
import dbms.planner.CostBasedPlanner;
import dbms.planner.plan.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PlannerCostTest {
    private static final double NEVER_INDEX = 1_000_000;

    /** 100 rows with a unique id, so an equality on id matches 1 row. */
    private static Database hundredRows(IndexMode mode) {
        List<Row> rows = new ArrayList<>();
        for (long i = 0; i < 100; i++) rows.add(new Row(List.of(i, "name" + i)));
        Database database = new Database(mode);
        database.addTable("data", new Table(List.of(new Column("id"), new Column("name")), rows));
        return database;
    }

    private static AstNode parse(String sql) { return new JSqlParserAdapter().parse(sql); }

    private static Plan accessPath(Plan plan) {
        if (plan instanceof DistinctPlan distinct) plan = distinct.input();
        return assertInstanceOf(ProjectPlan.class, plan).input();
    }

    private static Table run(Plan plan, Database database) { return new SimpleEvaluator().evaluate(plan, database); }

    @Test void estimatesCostOfScanAndFilteredScan() {
        Database database = hundredRows(IndexMode.LAZY);
        CostBasedPlanner planner = new CostBasedPlanner();
        ScanPlan scan = new ScanPlan("data");
        FilterPlan filtered = (FilterPlan) accessPath(planner.plan(parse("SELECT * FROM data WHERE id <> 7"), database));

        assertEquals(100, planner.cost(scan, database));      // read 100 rows
        assertEquals(125, planner.cost(filtered, database));  // read 100 rows, test the predicate on each
        assertEquals(11, planner.cost(IndexScanPlan.equal("data", "id", 7L), database)); // probe 10 + 1 matching row
    }

    @Test void choiceChangesWhenIndexProbeCostChanges() {
        Database database = hundredRows(IndexMode.LAZY);
        var ast = parse("SELECT * FROM data WHERE id = 7");
        Row expected = new Row(List.of(7L, "name7"));

        CostBasedPlanner cheapProbe = new CostBasedPlanner(10);
        Plan indexed = cheapProbe.plan(ast, database);
        assertInstanceOf(IndexScanPlan.class, accessPath(indexed));
        assertEquals(List.of(expected), run(indexed, database).rows());

        CostBasedPlanner dearProbe = new CostBasedPlanner(500);
        Plan scanned = dearProbe.plan(ast, database);
        FilterPlan filter = assertInstanceOf(FilterPlan.class, accessPath(scanned));
        assertInstanceOf(ScanPlan.class, filter.input());
        assertEquals(List.of(expected), run(scanned, database).rows());

        // The chosen plan is the cheaper one under each planner's own costs.
        Plan indexScan = accessPath(indexed);
        assertTrue(cheapProbe.cost(indexScan, database) < cheapProbe.cost(filter, database));
        assertTrue(dearProbe.cost(filter, database) < dearProbe.cost(indexScan, database));
    }

    @Test void noneModeNeverPlansAnIndexScan() {
        var ast = parse("SELECT * FROM data WHERE id = 7");
        Plan lazy = new CostBasedPlanner(0).plan(ast, hundredRows(IndexMode.LAZY));
        Plan none = new CostBasedPlanner(0).plan(ast, hundredRows(IndexMode.NONE));
        assertInstanceOf(IndexScanPlan.class, accessPath(lazy));
        assertInstanceOf(FilterPlan.class, accessPath(none));
        assertEquals(run(lazy, hundredRows(IndexMode.LAZY)).rows(), run(none, hundredRows(IndexMode.NONE)).rows());
    }

    private static Database mixedValues(IndexMode mode) {
        List<Row> rows = new ArrayList<>();
        for (long i = 0; i < 20; i++) {
            Object num = i % 4 == 0 ? (Object) (double) (i % 3) : (Object) (i % 3); // 1.0 and 1 must match each other
            Object name = i % 5 == 0 ? NullValue.INSTANCE : "n" + (i % 4);
            Object mixed = i == 3 ? "x" : (Object) i;
            Object nan = i == 4 ? (Object) Double.NaN : (Object) i;
            rows.add(new Row(List.of(i, num, name, mixed, nan, NullValue.INSTANCE)));
        }
        Database database = new Database(mode);
        database.addTable("data", new Table(List.of(new Column("id"), new Column("num"), new Column("name"),
                new Column("mixed"), new Column("nan"), new Column("empty")), rows));
        database.addTable("none", new Table(List.of(new Column("id")), List.of()));
        return database;
    }

    @Test void indexScanAndFilteredScanReturnSameRows() {
        List<String> queries = List.of(
                "SELECT * FROM data WHERE id = 7", "SELECT * FROM data WHERE 7 = id",
                "SELECT * FROM data WHERE id = 7.0", "SELECT * FROM data WHERE id = 99",
                "SELECT * FROM data WHERE num = 1", "SELECT * FROM data WHERE num = 1.0",
                "SELECT * FROM data WHERE num = 0", "SELECT * FROM data WHERE name = 'n1'",
                "SELECT * FROM data WHERE name = 'nobody'", "SELECT DISTINCT num FROM data WHERE num = 2",
                "SELECT * FROM data WHERE empty = 1", "SELECT * FROM data WHERE empty = 'x'");
        for (IndexMode mode : List.of(IndexMode.LAZY, IndexMode.ALL)) {
            Database database = mixedValues(mode);
            for (String sql : queries) {
                Plan indexed = new CostBasedPlanner(0).plan(parse(sql), database);
                Plan scanned = new CostBasedPlanner(NEVER_INDEX).plan(parse(sql), database);
                assertInstanceOf(IndexScanPlan.class, accessPath(indexed), sql);
                assertInstanceOf(FilterPlan.class, accessPath(scanned), sql);
                assertEquals(run(scanned, database).rows(), run(indexed, database).rows(), sql);
            }
        }
    }

    @Test void emptyTableReturnsNoRowsWhicheverPlanIsChosen() {
        Database database = mixedValues(IndexMode.LAZY);
        for (double probe : new double[] {0, NEVER_INDEX}) {
            Plan plan = new CostBasedPlanner(probe).plan(parse("SELECT * FROM none WHERE id = 1"), database);
            assertEquals(List.of(), run(plan, database).rows());
        }
    }

    @Test void usesFilteredScanWhenIndexLookupIsNotLegal() {
        Database database = mixedValues(IndexMode.LAZY);
        for (String sql : List.of(
                "SELECT * FROM data WHERE id <> 7",                // not an index-servable comparison
                "SELECT * FROM data WHERE id = 7 OR num = 1",      // OR cannot be split into index + filter
                "SELECT * FROM data WHERE id = num",               // no literal
                "SELECT * FROM data WHERE mixed = 1",              // column mixes numbers and a string
                "SELECT * FROM data WHERE nan = 1",                // column holds NaN, which cannot be ordered
                "SELECT * FROM data WHERE name = 5")) {            // string column, numeric literal
            FilterPlan filter = assertInstanceOf(FilterPlan.class,
                    accessPath(new CostBasedPlanner(0).plan(parse(sql), database)), sql);
            assertInstanceOf(ScanPlan.class, filter.input(), sql);
        }
        // The scan reports the type error, exactly as before; the index never hides it.
        Plan mixed = new CostBasedPlanner(0).plan(parse("SELECT * FROM data WHERE mixed = 1"), database);
        assertThrows(IllegalArgumentException.class, () -> run(mixed, database));
    }

    @Test void replacingATableDropsItsOldIndex() {
        Database database = hundredRows(IndexMode.LAZY);
        var ast = parse("SELECT * FROM data WHERE id = 7");
        assertEquals(1, run(new CostBasedPlanner(0).plan(ast, database), database).rows().size());
        database.replaceTable("data", new Table(List.of(new Column("id"), new Column("name")),
                List.of(new Row(List.of(7L, "a")), new Row(List.of(7L, "b")))));
        assertEquals(2, run(new CostBasedPlanner(0).plan(ast, database), database).rows().size());
    }

    @Test void replaceTableDropsTheIndexAndInsertIsVisible() {
        Database database = new Database(IndexMode.ALL);
        database.addTable("data", new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("name", ColumnType.TEXT)),
                List.of(new Row(List.of(7L, "a")))));
        var ast = parse("SELECT name FROM data WHERE id = 7");
        assertEquals(List.of(new Row(List.of("a"))), run(new CostBasedPlanner(0).plan(ast, database), database).rows());

        new SimpleEvaluator().evaluate(new CostBasedPlanner().plan(
                parse("INSERT INTO data VALUES (7, 'b')"), database), database);
        assertEquals(List.of(new Row(List.of("a")), new Row(List.of("b"))),
                run(new CostBasedPlanner(0).plan(ast, database), database).rows());
    }

    @Test void orderByAndLimitStayOutsideTheIndexChoice() {
        Database database = hundredRows(IndexMode.LAZY);
        Plan plan = new CostBasedPlanner().plan(
                parse("SELECT name FROM data WHERE id = 7 ORDER BY name LIMIT 1"), database);
        LimitPlan limit = assertInstanceOf(LimitPlan.class, plan);
        ProjectPlan project = assertInstanceOf(ProjectPlan.class, limit.input());
        SortPlan sort = assertInstanceOf(SortPlan.class, project.input());
        assertInstanceOf(IndexScanPlan.class, sort.input());
        assertEquals(List.of(new Row(List.of("name7"))), run(plan, database).rows());
    }

    @Test void rollbackDropsIndexesBuiltDuringTheTransaction() {
        Database database = new Database(IndexMode.ALL);
        database.addTable("data", new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("name", ColumnType.TEXT)),
                List.of(new Row(List.of(1L, "Ada")))));
        CostBasedPlanner planner = new CostBasedPlanner(0);
        SimpleEvaluator evaluator = new SimpleEvaluator();
        evaluator.evaluate(planner.plan(parse("BEGIN"), database), database);
        evaluator.evaluate(planner.plan(parse("INSERT INTO data VALUES (1, 'Lin')"), database), database);
        evaluator.evaluate(planner.plan(parse("ROLLBACK"), database), database);
        assertEquals(List.of(new Row(List.of("Ada"))),
                run(planner.plan(parse("SELECT name FROM data WHERE id = 1"), database), database).rows());
    }

    @Test void explainShowsTheChosenIndexScan() {
        Database database = hundredRows(IndexMode.LAZY);
        Table result = run(new CostBasedPlanner().plan(
                parse("EXPLAIN SELECT name FROM data WHERE id = 7"), database), database);
        assertTrue(result.toString().contains("IndexScan data.id = 7: cost 11"));
        assertFalse(result.toString().contains("name7"));
    }
}
