package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.AstNode;
import dbms.planner.CostBasedPlanner;
import dbms.planner.SimplePlanner;
import dbms.planner.plan.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class IndexRangeTest {
    /** One comparison per tree level, matching {@link dbms.planner.CostBasedPlanner}. */
    private static double indexProbe(double tableRows) {
        return (Math.log(tableRows) / Math.log(2)) * 0.25;
    }

    /** 10,000 people: unique id, 50 cities, ages 18 to 80. */
    private static Database people() {
        List<Row> rows = new ArrayList<>();
        for (long i = 0; i < 10_000; i++) rows.add(new Row(List.of(i, "c" + (i % 50), 18 + (i % 63))));
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("id"), new Column("city"), new Column("age")), rows));
        createIndex(database, "CREATE INDEX id_idx ON data (id)");
        createIndex(database, "CREATE INDEX city_idx ON data (city)");
        createIndex(database, "CREATE INDEX age_idx ON data (age)");
        return database;
    }

    private static void createIndex(Database database, String sql) {
        new SimpleEvaluator().evaluate(new SimplePlanner().plan(parse(sql), database), database);
    }

    private static AstNode parse(String sql) { return new JSqlParserAdapter().parse(sql); }

    private static Plan accessPath(Plan plan) {
        if (plan instanceof DistinctPlan distinct) plan = distinct.input();
        return assertInstanceOf(ProjectPlan.class, plan).input();
    }

    private static Table run(Plan plan, Database database) { return new SimpleEvaluator().evaluate(plan, database); }

    @Test void wherePlusGroupByUsesTheIndexAndMatchesTheScan() {
        Database database = people();
        String sql = "SELECT city, COUNT(*) FROM data WHERE city = 'c7' GROUP BY city";
        Plan indexed = new CostBasedPlanner().plan(parse(sql), database);
        Plan scanned = new SimplePlanner().plan(parse(sql), database);

        GroupByPlan grouped = assertInstanceOf(GroupByPlan.class, assertInstanceOf(ProjectPlan.class, indexed).input());
        assertInstanceOf(IndexScanPlan.class, grouped.input());
        assertInstanceOf(FilterPlan.class, assertInstanceOf(GroupByPlan.class,
                assertInstanceOf(ProjectPlan.class, scanned).input()).input());

        assertEquals(List.of(new Row(List.of("c7", 200L))), run(indexed, database).rows());
        assertEquals(run(scanned, database).rows(), run(indexed, database).rows());
    }

    @Test void equalityIndexPlusResidualFilterBeatsFullScan() {
        Database database = people();
        CostBasedPlanner planner = new CostBasedPlanner();
        String sql = "SELECT * FROM data WHERE city = 'c7' AND age > 30";

        Plan chosen = planner.plan(parse(sql), database);
        FilterPlan residual = assertInstanceOf(FilterPlan.class, accessPath(chosen));
        IndexScanPlan index = assertInstanceOf(IndexScanPlan.class, residual.input());
        assertEquals("city", index.column());
        assertTrue(index.isEquality());
        // Tree descent plus 10,000 / 50 cities = 200 rows, plus 200 * 0.25 to test age.
        assertEquals(indexProbe(10_000) + 250, planner.cost(residual, database), 1e-9);
        Plan scanned = new SimplePlanner().plan(parse(sql), database);
        assertEquals(12_500, planner.cost(accessPath(scanned), database));  // 10,000 rows * 1.25

        assertFalse(run(chosen, database).rows().isEmpty());
        assertEquals(run(scanned, database).rows(), run(chosen, database).rows());
    }

    @Test void choosesTheCheapestIndexedClauseAndFiltersTheRest() {
        Database database = people();
        Plan plan = new CostBasedPlanner().plan(
                parse("SELECT * FROM data WHERE city = 'c7' AND age > 30 AND id = 57"), database);
        FilterPlan residual = assertInstanceOf(FilterPlan.class, accessPath(plan));
        assertEquals("id", assertInstanceOf(IndexScanPlan.class, residual.input()).column()); // 1 row beats 200
        // The other two clauses stay AND-ed, in their original order.
        assertEquals("(city = 'c7') AND (age > 30)", describe(residual.predicate()));
    }

    @Test void rangesAndBetweenUseTheIndexWhenCheaper() {
        Database database = people();
        for (String where : List.of("age >= 70", "70 <= age", "age > 69", "age < 20", "age <= 20",
                "age BETWEEN 20 AND 25", "city > 'c8'")) {
            Plan chosen = new CostBasedPlanner().plan(parse("SELECT * FROM data WHERE " + where), database);
            Plan scanned = new SimplePlanner().plan(parse("SELECT * FROM data WHERE " + where), database);
            assertInstanceOf(IndexScanPlan.class, accessPath(chosen), where);
            assertInstanceOf(FilterPlan.class, accessPath(scanned), where);
            assertEquals(run(scanned, database).rows(), run(chosen, database).rows(), where);
        }
        // No histogram: a one-sided range is a third of 10,000 rows, BETWEEN is 0.005.
        CostBasedPlanner planner = new CostBasedPlanner();
        assertEquals(indexProbe(10_000) + 10_000 / 3.0, planner.cost(
                accessPath(planner.plan(parse("SELECT * FROM data WHERE age >= 70"), database)), database), 1e-9);
        assertEquals(indexProbe(10_000) + 50, planner.cost(
                accessPath(planner.plan(parse("SELECT * FROM data WHERE age BETWEEN 20 AND 25"), database)), database), 1e-9);
    }

    private static Database boundaries(boolean withNulls) {
        List<Row> rows = new ArrayList<>();
        Object[] ages = {5L, 5.0, 7L, 7L, 9.5, 12L, 3L, 5L};
        for (int i = 0; i < ages.length; i++) rows.add(new Row(List.of((long) i, ages[i], "n" + i % 3)));
        if (withNulls) rows.add(new Row(List.of(8L, NullValue.INSTANCE, NullValue.INSTANCE)));
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("id"), new Column("age"), new Column("name")), rows));
        createIndex(database, "CREATE INDEX id_idx ON data (id)");
        createIndex(database, "CREATE INDEX age_idx ON data (age)");
        createIndex(database, "CREATE INDEX name_idx ON data (name)");
        return database;
    }

    private static void assertSameRowsEitherWay(Database database, List<String> wheres) {
        for (String where : wheres) {
            String sql = "SELECT * FROM data WHERE " + where;
            Plan indexed = new CostBasedPlanner().plan(parse(sql), database);
            Plan scanned = new SimplePlanner().plan(parse(sql), database);
            assertNotEquals(indexed, scanned, where);
            assertEquals(run(scanned, database).rows(), run(indexed, database).rows(), where);
        }
    }

    @Test void indexAndScanAgreeOnBoundaryCases() {
        assertSameRowsEitherWay(boundaries(false), List.of("age > 5", "age >= 5", "age < 7", "age <= 7",
                "age = 5", "age = 5.0", "age > 7.5", "age > 100", "age < 0", "age BETWEEN 5 AND 7",
                "age BETWEEN 7 AND 5", "age BETWEEN 5.0 AND 9.5", "age BETWEEN 6 AND 6", "7 < age",
                "name >= 'n1'", "name < 'n1'", "id > 2 AND age < 10", "age = 5 AND id > 0 AND id < 7"));
    }

    @Test void nullCellsNeverMatchARange() {
        // Only single comparisons here: BETWEEN and AND over a NULL cell are not NULL-safe on this base yet.
        assertSameRowsEitherWay(boundaries(true), List.of("age > 5", "age <= 7", "age = 5", "name >= 'n1'", "7 < age"));
    }

    @Test void clausesNoIndexCanServeStayOnTheScan() {
        Database database = people();
        for (String where : List.of("age <> 30", "NOT age > 30", "age NOT BETWEEN 20 AND 25",
                "age > 30 OR id = 7", "id = age")) {
            FilterPlan filter = assertInstanceOf(FilterPlan.class,
                    accessPath(new CostBasedPlanner().plan(parse("SELECT * FROM data WHERE " + where), database)), where);
            assertInstanceOf(ScanPlan.class, filter.input(), where);
        }
    }

    /** Renders the AND chain the planner rebuilt, e.g. (a) AND (b). */
    private static String describe(dbms.parser.ast.ExpressionAst expression) {
        if (expression instanceof dbms.parser.ast.BooleanExpressionAst bool) {
            return describe(bool.left()) + " AND " + describe(bool.right());
        }
        var comparison = (dbms.parser.ast.BinaryExpressionAst) expression;
        String operator = comparison.operator() == dbms.parser.ast.BinaryOperator.EQUAL ? "=" : ">";
        var column = (dbms.parser.ast.ColumnAst) comparison.left();
        Object value = ((dbms.parser.ast.LiteralAst) comparison.right()).value();
        return "(" + column.name() + " " + operator + " " + (value instanceof String ? "'" + value + "'" : value) + ")";
    }
}
