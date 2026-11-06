package dbms;

import dbms.data.Database;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Table;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.AstNode;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.JoinType;
import dbms.parser.ast.SelectAst;
import dbms.planner.CostBasedPlanner;
import dbms.planner.Planner;
import dbms.planner.SimplePlanner;
import dbms.planner.plan.FilterPlan;
import dbms.planner.plan.JoinMethod;
import dbms.planner.plan.JoinPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.ScanPlan;
import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JoinOuterTest {
    private static final Object NULL = NullValue.INSTANCE;
    private static final String ON = " ON people.id = orders.person_id";
    private static final String SELECT = "SELECT people.name, orders.item FROM people ";

    // ---- helpers ----
    private static AstNode parse(String sql) { return new JSqlParserAdapter().parse(sql); }

    private static Table run(Database db, String sql, Planner planner) {
        return new SimpleEvaluator().evaluate(planner.plan(parse(sql), db), db);
    }

    private static Table run(Database db, String sql) { return run(db, sql, new CostBasedPlanner()); }

    private static Row row(Object... values) { return new Row(List.of(values)); }

    private static List<Row> sorted(List<Row> rows) {
        return rows.stream().sorted(Comparator.comparing(Row::toString)).toList();
    }

    /** Same rows from the cost-based planner (pushdown) and the simple planner (filter above join). */
    private static void assertRows(Database db, String sql, Row... expected) {
        assertEquals(sorted(List.of(expected)), sorted(run(db, sql, new CostBasedPlanner()).rows()), sql);
        assertEquals(sorted(List.of(expected)), sorted(run(db, sql, new SimplePlanner()).rows()), sql);
    }

    private static Database seeded() {
        Database db = new Database();
        run(db, "CREATE TABLE people (id INTEGER, name TEXT)");
        run(db, "CREATE TABLE orders (id INTEGER, person_id INTEGER, item TEXT)");
        run(db, "INSERT INTO people (id, name) VALUES (1, 'Ada'), (2, 'Lin'), (3, 'Bea')");
        run(db, "INSERT INTO orders (id, person_id, item) VALUES (10, 1, 'pen'), (11, 1, 'ink'), (12, 2, 'cap'), (13, 99, 'orphan')");
        return db;
    }

    private static JoinPlan findJoin(Plan plan) {
        if (plan instanceof JoinPlan join) return join;
        if (plan instanceof ProjectPlan project) return findJoin(project.input());
        if (plan instanceof FilterPlan filter) return findJoin(filter.input());
        throw new AssertionError(plan);
    }

    private static List<String> explain(Database db, String sql) {
        return run(db, "EXPLAIN " + sql).rows().stream().map(r -> (String) r.valueAt(0)).toList();
    }

    // ---- parsing ----
    @Test void everySpellingParsesToItsType() {
        String[][] cases = {{"JOIN", "INNER"}, {"INNER JOIN", "INNER"},
                {"LEFT JOIN", "LEFT"}, {"LEFT OUTER JOIN", "LEFT"},
                {"RIGHT JOIN", "RIGHT"}, {"RIGHT OUTER JOIN", "RIGHT"},
                {"FULL JOIN", "FULL"}, {"FULL OUTER JOIN", "FULL"}};
        for (String[] c : cases) {
            SelectAst select = (SelectAst) parse("SELECT * FROM people " + c[0] + " orders" + ON);
            assertEquals(JoinType.valueOf(c[1]), select.join().orElseThrow().joinType(), c[0]);
        }
    }

    @Test void unknownColumnInAnOuterJoinStillErrors() {
        Database empty = new Database();
        run(empty, "CREATE TABLE people (id INTEGER, name TEXT)");
        run(empty, "CREATE TABLE orders (id INTEGER, person_id INTEGER, item TEXT)");
        assertThrows(IllegalArgumentException.class, () -> run(empty,
                "SELECT * FROM people LEFT JOIN orders ON people.unknown = orders.person_id"));
    }

    // ---- matched rows + unmatched rows on the preserved side ----
    @Test void leftJoinKeepsUnmatchedLeftRowsOnce() {
        assertRows(seeded(), SELECT + "LEFT JOIN orders" + ON,
                row("Ada", "pen"), row("Ada", "ink"), row("Lin", "cap"), row("Bea", NULL));
    }

    @Test void rightJoinKeepsUnmatchedRightRowsOnce() {
        assertRows(seeded(), SELECT + "RIGHT JOIN orders" + ON,
                row("Ada", "pen"), row("Ada", "ink"), row("Lin", "cap"), row(NULL, "orphan"));
    }

    @Test void fullJoinKeepsBothSides() {
        assertRows(seeded(), SELECT + "FULL OUTER JOIN orders" + ON,
                row("Ada", "pen"), row("Ada", "ink"), row("Lin", "cap"), row("Bea", NULL), row(NULL, "orphan"));
    }

    @Test void selectStarPadsWithNullsInWrittenColumnOrder() {
        Table result = run(seeded(), "SELECT * FROM people LEFT JOIN orders" + ON);
        assertEquals(List.of("people.id", "people.name", "orders.id", "orders.person_id", "orders.item"),
                result.schema().stream().map(c -> c.name()).toList());
        assertTrue(result.rows().contains(row(3L, "Bea", NULL, NULL, NULL)));
    }

    @Test void nullKeysOnThePreservedSideArePaddedNotDropped() {
        Database db = seeded();
        run(db, "INSERT INTO people (id, name) VALUES (NULL, 'NullPerson')");
        run(db, "INSERT INTO orders (id, person_id, item) VALUES (14, NULL, 'null-order')");
        assertRows(db, SELECT + "LEFT JOIN orders" + ON,
                row("Ada", "pen"), row("Ada", "ink"), row("Lin", "cap"), row("Bea", NULL), row("NullPerson", NULL));
        assertRows(db, SELECT + "RIGHT JOIN orders" + ON,
                row("Ada", "pen"), row("Ada", "ink"), row("Lin", "cap"), row(NULL, "orphan"), row(NULL, "null-order"));
        assertRows(db, SELECT + "FULL JOIN orders" + ON,
                row("Ada", "pen"), row("Ada", "ink"), row("Lin", "cap"), row("Bea", NULL),
                row("NullPerson", NULL), row(NULL, "orphan"), row(NULL, "null-order"));
    }

    // ---- no matches at all / empty tables ----
    @Test void tableWithNoMatchesAtAll() {
        Database db = new Database();
        run(db, "CREATE TABLE a (value INTEGER, label TEXT)");
        run(db, "CREATE TABLE b (value INTEGER, label TEXT)");
        run(db, "INSERT INTO a VALUES (1, 'a1'), (2, 'a2')");
        run(db, "INSERT INTO b VALUES (7, 'b7')");
        String on = " ON a.value = b.value";
        assertRows(db, "SELECT a.label, b.label FROM a LEFT JOIN b" + on, row("a1", NULL), row("a2", NULL));
        assertRows(db, "SELECT a.label, b.label FROM a RIGHT JOIN b" + on, row(NULL, "b7"));
        assertRows(db, "SELECT a.label, b.label FROM a FULL JOIN b" + on,
                row("a1", NULL), row("a2", NULL), row(NULL, "b7"));

        run(db, "CREATE TABLE c (value INTEGER, label TEXT)");
        assertRows(db, "SELECT a.label, c.label FROM a LEFT JOIN c ON a.value = c.value",
                row("a1", NULL), row("a2", NULL));
        assertRows(db, "SELECT a.label, c.label FROM a RIGHT JOIN c ON a.value = c.value");
    }

    @Test void inequalityOuterJoin() {
        Database db = new Database();
        run(db, "CREATE TABLE a (value INTEGER, label TEXT)");
        run(db, "CREATE TABLE b (value INTEGER, label TEXT)");
        run(db, "INSERT INTO a VALUES (1, 'a1'), (5, 'a5')");
        run(db, "INSERT INTO b VALUES (3, 'b3')");
        assertRows(db, "SELECT a.label, b.label FROM a LEFT JOIN b ON a.value < b.value",
                row("a1", "b3"), row("a5", NULL));
    }

    // ---- read order: exercises the "unmatched inner rows" path ----
    @Test void bothReadOrdersGiveTheSameRows() {
        Database db = seeded();
        ExpressionAst on = new BinaryExpressionAst(new ColumnAst("people", "id"),
                BinaryOperator.EQUAL, new ColumnAst("orders", "person_id"));
        for (JoinType type : JoinType.values()) {
            Table first = new SimpleEvaluator().evaluate(new JoinPlan(new ScanPlan("people"),
                    new ScanPlan("orders"), on, type, JoinMethod.NESTED_LOOP, true, List.of()), db);
            Table second = new SimpleEvaluator().evaluate(new JoinPlan(new ScanPlan("people"),
                    new ScanPlan("orders"), on, type, JoinMethod.NESTED_LOOP, false, List.of()), db);
            assertEquals(sorted(first.rows()), sorted(second.rows()), type.toString());
            assertEquals(first.schema(), second.schema(), type.toString());
        }
    }

    // ---- WHERE semantics and pushdown ----
    @Test void whereOnTheNullSuppliedSideStaysAboveTheJoin() {
        Database db = seeded();
        String sql = SELECT + "LEFT JOIN orders" + ON + " WHERE orders.item = 'pen'";
        Plan plan = new CostBasedPlanner().plan(parse(sql), db);
        assertInstanceOf(FilterPlan.class, assertInstanceOf(ProjectPlan.class, plan).input());
        assertInstanceOf(ScanPlan.class, findJoin(plan).right());
        assertRows(db, sql, row("Ada", "pen"));

        assertRows(db, SELECT + "LEFT JOIN orders" + ON + " WHERE orders.item IS NULL", row("Bea", NULL));
    }

    @Test void whereOnThePreservedSideIsPushedDown() {
        Database db = seeded();
        String sql = SELECT + "LEFT JOIN orders" + ON + " WHERE people.name = 'Bea'";
        Plan plan = new CostBasedPlanner().plan(parse(sql), db);
        assertInstanceOf(JoinPlan.class, assertInstanceOf(ProjectPlan.class, plan).input());
        assertInstanceOf(FilterPlan.class, findJoin(plan).left());
        assertRows(db, sql, row("Bea", NULL));
    }

    @Test void rightJoinPushdownMirrorsLeft() {
        Database db = seeded();
        String pushed = SELECT + "RIGHT JOIN orders" + ON + " WHERE orders.item = 'orphan'";
        assertInstanceOf(FilterPlan.class, findJoin(new CostBasedPlanner().plan(parse(pushed), db)).right());
        assertRows(db, pushed, row(NULL, "orphan"));

        String above = SELECT + "RIGHT JOIN orders" + ON + " WHERE people.name = 'Ada'";
        assertInstanceOf(ScanPlan.class, findJoin(new CostBasedPlanner().plan(parse(above), db)).left());
        assertRows(db, above, row("Ada", "pen"), row("Ada", "ink"));
    }

    @Test void fullJoinPushesNothingDown() {
        Database db = seeded();
        String sql = SELECT + "FULL JOIN orders" + ON + " WHERE people.name = 'Ada'";
        JoinPlan join = findJoin(new CostBasedPlanner().plan(parse(sql), db));
        assertInstanceOf(ScanPlan.class, join.left());
        assertInstanceOf(ScanPlan.class, join.right());
        assertRows(db, sql, row("Ada", "pen"), row("Ada", "ink"));
        assertRows(db, SELECT + "FULL JOIN orders" + ON + " WHERE orders.item IS NULL", row("Bea", NULL));
    }

    // ---- planning: outer joins are nested loop only ----
    @Test void outerJoinStaysNestedLoopEvenWithAnIndex() {
        Database db = seeded();
        run(db, "CREATE INDEX person_idx ON orders (person_id)");
        String left = SELECT + "LEFT JOIN orders" + ON;

        assertEquals(JoinMethod.NESTED_LOOP, findJoin(new CostBasedPlanner().plan(parse(left), db)).method());
        List<String> lines = explain(db, left);
        assertTrue(lines.stream().noneMatch(l -> l.startsWith("Index nested loop") || l.startsWith("Hash join")), lines::toString);
        assertRows(db, left, row("Ada", "pen"), row("Ada", "ink"), row("Lin", "cap"), row("Bea", NULL));

        // sanity: the same query as an inner join still offers the index
        assertTrue(explain(db, SELECT + "JOIN orders" + ON).stream().anyMatch(l -> l.startsWith("Index nested loop")));
    }

    @Test void evaluatorRefusesAnOuterJoinWithAnInnerOnlyMethod() {
        Database db = seeded();
        ExpressionAst on = new BinaryExpressionAst(new ColumnAst("people", "id"),
                BinaryOperator.EQUAL, new ColumnAst("orders", "person_id"));
        JoinPlan hash = new JoinPlan(new ScanPlan("people"), new ScanPlan("orders"), on,
                JoinType.LEFT, JoinMethod.HASH, true, List.of());
        assertThrows(UnsupportedOperationException.class, () -> new SimpleEvaluator().evaluate(hash, db));
    }

    // ---- EXPLAIN ----
    @Test void explainShowsTheJoinTypeAndOnlyNestedLoop() {
        Database db = seeded();
        List<String> lines = explain(db, SELECT + "LEFT JOIN orders" + ON);
        assertEquals(1, lines.stream().filter(l -> l.startsWith("Nested loop join, ")).count(), lines::toString);
        assertTrue(lines.stream().anyMatch(l -> l.contains("(chosen)")));
        assertTrue(lines.stream().anyMatch(l -> l.contains("Match people.id = orders.person_id")
                && l.contains("LEFT join keeps unmatched rows")), lines::toString);

        // no candidates (SimplePlanner path): the Join line names the type
        String plain = run(db, "EXPLAIN SELECT * FROM people LEFT JOIN orders" + ON, new SimplePlanner()).toString();
        assertTrue(plain.contains("Join (LEFT): people.id = orders.person_id"), plain);
    }
}