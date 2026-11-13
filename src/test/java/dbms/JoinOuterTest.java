package dbms;

import dbms.data.Database;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Column;
import dbms.data.ColumnType;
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
import java.util.ArrayList;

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
    @Test void everyMethodAndReadOrderGivesTheSameRows() {
        Database db = seeded();
        run(db, "INSERT INTO people (id, name) VALUES (NULL, 'NullPerson')");
        run(db, "INSERT INTO orders (id, person_id, item) VALUES (14, NULL, 'null-order')");
        run(db, "CREATE INDEX people_idx ON people (id)");
        run(db, "CREATE INDEX person_idx ON orders (person_id)");
        ExpressionAst on = new BinaryExpressionAst(new ColumnAst("people", "id"),
                BinaryOperator.EQUAL, new ColumnAst("orders", "person_id"));
        SimpleEvaluator evaluator = new SimpleEvaluator();
        for (JoinType type : JoinType.values()) {
            Table expected = evaluator.evaluate(new JoinPlan(new ScanPlan("people"), new ScanPlan("orders"),
                    on, type, JoinMethod.NESTED_LOOP, true, List.of()), db);
            for (JoinMethod method : JoinMethod.values()) {
                for (boolean leftFirst : new boolean[] {true, false}) {
                    Table actual = evaluator.evaluate(new JoinPlan(new ScanPlan("people"), new ScanPlan("orders"),
                            on, type, method, leftFirst, List.of()), db);
                    String name = type + " " + method + " leftFirst=" + leftFirst;
                    assertEquals(sorted(expected.rows()), sorted(actual.rows()), name);
                    assertEquals(expected.schema(), actual.schema(), name);
                }
            }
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

    // ---- EXPLAIN ----
    @Test void explainShowsTheJoinType() {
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

    /** people ids 0..people-1; order i references person i + offset, so both sides have unmatched rows. */
    private static Database bulk(int people, int orders, int offset) {
        Database db = new Database();
        List<Row> personRows = new ArrayList<>();
        for (long id = 0; id < people; id++) personRows.add(row(id, "p" + id));
        List<Row> orderRows = new ArrayList<>();
        for (long id = 0; id < orders; id++) orderRows.add(row(id, id + offset, "item" + id));
        db.addTable("people", new Table(List.of(new Column("id", ColumnType.INTEGER),
                new Column("name", ColumnType.TEXT)), personRows));
        db.addTable("orders", new Table(List.of(new Column("id", ColumnType.INTEGER),
                new Column("person_id", ColumnType.INTEGER), new Column("item", ColumnType.TEXT)), orderRows));
        return db;
    }

    private static void assertChosenAndCorrect(Database db, String sql, JoinMethod method, int rowCount) {
        Plan plan = new CostBasedPlanner().plan(parse(sql), db);
        assertEquals(method, findJoin(plan).method(), sql);
        Table chosen = new SimpleEvaluator().evaluate(plan, db);
        Table nested = run(db, sql, new SimplePlanner());
        assertEquals(rowCount, chosen.rows().size(), sql);
        assertEquals(sorted(nested.rows()), sorted(chosen.rows()), sql);
    }

    @Test void outerJoinsUseHashJoinWhenItIsCheaper() {
        Database db = bulk(100, 100, 50);   // 50 matches, 50 unmatched people, 50 unmatched orders
        String join = " JOIN orders" + ON;
        assertChosenAndCorrect(db, SELECT + "LEFT" + join, JoinMethod.HASH, 100);
        assertChosenAndCorrect(db, SELECT + "RIGHT" + join, JoinMethod.HASH, 100);
        assertChosenAndCorrect(db, SELECT + "FULL" + join, JoinMethod.HASH, 150);
        List<String> lines = explain(db, SELECT + "LEFT" + join);
        assertTrue(lines.stream().anyMatch(l -> l.contains("Probe hash table with")
                && l.contains("LEFT join keeps unmatched rows")), lines::toString);
    }

    @Test void outerJoinsUseIndexNestedLoopWhenItIsCheaper() {
        Database db = bulk(10, 1000, 5);    // 5 matches, 5 unmatched people, 995 unmatched orders
        run(db, "CREATE INDEX person_idx ON orders (person_id)");
        String join = " JOIN orders" + ON;
        assertChosenAndCorrect(db, SELECT + "LEFT" + join, JoinMethod.INDEX_NESTED_LOOP, 10);
        assertChosenAndCorrect(db, SELECT + "RIGHT" + join, JoinMethod.INDEX_NESTED_LOOP, 1000);
        assertChosenAndCorrect(db, SELECT + "FULL" + join, JoinMethod.INDEX_NESTED_LOOP, 1005);
        // the full pass over a preserved inner side is shown only when it happens
        assertTrue(explain(db, SELECT + "LEFT" + join).stream().noneMatch(l -> l.contains("Emit unmatched")));
        assertTrue(explain(db, SELECT + "RIGHT" + join).stream()
                .anyMatch(l -> l.contains("Emit unmatched orders rows")));
    }
}