package dbms;

import dbms.data.Column;
import dbms.data.ColumnType;
import dbms.data.Database;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Table;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.AstNode;
import dbms.planner.CostBasedPlanner;
import dbms.planner.SimplePlanner;
import dbms.planner.plan.DistinctPlan;
import dbms.planner.plan.ExplainPlan;
import dbms.planner.plan.FilterPlan;
import dbms.planner.plan.JoinCandidate;
import dbms.planner.plan.JoinPlan;
import dbms.planner.plan.LimitPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.SortPlan;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JoinPlanningTest {
    private static final String JOIN = " FROM people JOIN orders ON people.id = orders.person_id";

    @Test void chosenPlanChangesWithSize() {
        assertEquals("Nested loop, read people then orders",
                chosen(plan(peopleAndOrders(1, 50), "SELECT * " + JOIN)));
        assertEquals("Hash join, build people then read orders",
                chosen(plan(peopleAndOrders(100, 100), "SELECT * " + JOIN)));
        List<String> tied = explain(peopleAndOrders(100, 100), "SELECT * " + JOIN);
        assertEquals(1, tied.stream().filter(line -> line.startsWith("Nested loop")).count());
        assertTrue(tied.stream().anyMatch(line -> line.startsWith("Nested loop join, people then orders")));
    }

    @Test void chosenPlanChangesWithIndex() {
        Database plain = peopleAndOrders(10, 1000);
        assertEquals("Hash join, build people then read orders", chosen(plan(plain, "SELECT * " + JOIN)));

        Database indexed = peopleAndOrders(10, 1000);
        createIndex(indexed, "CREATE INDEX person_idx ON orders (person_id)");
        assertEquals("Index nested loop, read people then orders", chosen(plan(indexed, "SELECT * " + JOIN)));
    }

    @Test void mergeJoinMatchesNestedLoopWhenBothKeysAreIndexed() {
        Database database = new Database();
        database.addTable("people", peopleTable(List.of(
                new Row(List.of(1L, "Ada")),
                new Row(List.of(1L, "Amy")),
                new Row(List.of(2L, "Lin")),
                new Row(List.of(30.0, "Thirty")),
                new Row(List.of(NullValue.INSTANCE, "Nobody")))));
        database.addTable("orders", ordersTable(List.of(
                new Row(List.of(10L, 1L, "pen")),
                new Row(List.of(11L, 1L, "ink")),
                new Row(List.of(12L, 2L, "cap")),
                new Row(List.of(13L, 30L, "pin")),
                new Row(List.of(14L, NullValue.INSTANCE, "ghost")),
                new Row(List.of(15L, 9L, "orphan")))));
        createIndex(database, "CREATE INDEX people_idx ON people (id)");
        createIndex(database, "CREATE INDEX person_idx ON orders (person_id)");
        String sql = "SELECT people.name, orders.item " + JOIN;
        assertEquals("Merge join, people then orders", chosen(plan(database, sql)));
        assertSameRows(database, sql);

        List<String> lines = explain(database, sql);
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("Merge join, people then orders (chosen)")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("Read people.id in people_idx order")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("Read orders.person_id in person_idx order")));
        assertTrue(lines.stream().noneMatch(line -> line.contains("Sort ")));
        assertCostsAlign(lines);
    }

    @Test void mergeJoinSortsOnlyTheUnorderedSide() {
        Database database = seeded();
        List<String> lines = explain(database, "SELECT * " + JOIN);
        assertTrue(lines.stream().anyMatch(line -> line.contains("Sort people.id")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("Sort orders.person_id")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("Merge people.id = orders.person_id")));
        assertFalse(chosen(plan(database, "SELECT * " + JOIN)).startsWith("Merge join"));

        createIndex(database, "CREATE INDEX person_idx ON orders (person_id)");
        lines = explain(database, "SELECT * " + JOIN);
        assertTrue(lines.stream().anyMatch(line -> line.contains("Read orders.person_id in person_idx order")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("Sort people.id")));
        assertTrue(lines.stream().noneMatch(line -> line.contains("Sort orders.person_id")));
        assertCostsAlign(lines);
    }

    @Test void filterEstimateUsesIndexDistinctNotAScan() {
        String sql = "SELECT people.name, orders.item " + JOIN + " WHERE orders.item = 'pen'";
        Database plain = ordersWithTwoItems(80, 100);
        assertEquals("Hash join, build people then read orders", chosen(plan(plain, sql)));

        Database indexed = ordersWithTwoItems(80, 100);
        createIndex(indexed, "CREATE INDEX item_idx ON orders (item)");
        assertEquals("Hash join, build orders then read people", chosen(plan(indexed, sql)));
    }

    @Test void explainListsOnlyTheCheaperIndexNestedLoop() {
        Database smallOuter = peopleAndOrders(10, 1000);
        createIndex(smallOuter, "CREATE INDEX people_idx ON people (id)");
        createIndex(smallOuter, "CREATE INDEX person_idx ON orders (person_id)");
        List<String> lines = explain(smallOuter, "SELECT * " + JOIN);
        assertEquals(1, lines.stream().filter(line -> line.startsWith("Index nested loop")).count());
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("Index nested loop join, people then orders")));

        Database largeOuter = peopleAndOrders(1000, 10);
        createIndex(largeOuter, "CREATE INDEX people_idx ON people (id)");
        createIndex(largeOuter, "CREATE INDEX person_idx ON orders (person_id)");
        lines = explain(largeOuter, "SELECT * " + JOIN);
        assertEquals(1, lines.stream().filter(line -> line.startsWith("Index nested loop")).count());
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("Index nested loop join, orders then people")));
    }

    @Test void strategiesReturnTheSameRows() {
        String sql = "SELECT people.name, orders.item " + JOIN;
        assertSameRows(peopleAndOrders(20, 1), sql);
        assertSameRows(numericKeys(), sql);
        Database indexed = peopleAndOrders(10, 200);
        createIndex(indexed, "CREATE INDEX person_idx ON orders (person_id)");
        assertSameRows(indexed, sql);
    }

    @Test void nullKeysDoNotMatch() {
        Database database = hashSizedNulls();
        String sql = "SELECT people.name, orders.item " + JOIN;
        assertTrue(chosen(plan(database, sql)).startsWith("Hash join"));
        Table result = run(database, sql);
        assertTrue(result.rows().stream().noneMatch(row ->
                row.values().contains("NullPerson") || row.values().contains("ghost")));
        assertTrue(result.rows().contains(new Row(List.of("Ada", "pen"))));
    }

    @Test void duplicateKeysReturnEveryMatch() {
        Database database = hashSizedNulls();
        Table result = run(database, "SELECT people.name, orders.item " + JOIN);
        assertTrue(result.rows().contains(new Row(List.of("Ada", "pen"))));
        assertTrue(result.rows().contains(new Row(List.of("Ada", "ink"))));
    }

    @Test void selectStarKeepsWrittenColumnOrderWhenOrdersIsReadFirst() {
        Database database = peopleAndOrders(20, 1);
        String sql = "SELECT * " + JOIN;
        assertEquals("Nested loop, read orders then people", chosen(plan(database, sql)));
        Table result = run(database, sql);
        assertEquals(List.of(
                new Column("people.id", ColumnType.INTEGER),
                new Column("people.name", ColumnType.TEXT),
                new Column("orders.id", ColumnType.INTEGER),
                new Column("orders.person_id", ColumnType.INTEGER),
                new Column("orders.item", ColumnType.TEXT)), result.schema());
        assertEquals(List.of(new Row(List.of(0L, "p0", 0L, 0L, "item0"))), result.rows());
    }

    @Test void explainDoesNotExecuteCandidates() {
        Database database = new Database();
        database.addTable("people", new Table(List.of(new Column("id", ColumnType.TEXT), new Column("name", ColumnType.TEXT)),
                List.of(new Row(List.of("nope", "Ada")))));
        database.addTable("orders", new Table(
                List.of(new Column("id", ColumnType.INTEGER), new Column("person_id", ColumnType.INTEGER),
                        new Column("item", ColumnType.TEXT)),
                List.of(new Row(List.of(1L, 1L, "pen")))));
        String sql = "SELECT * " + JOIN;
        List<String> lines = explain(database, sql);
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("Nested loop")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("(chosen)")));
        assertThrows(IllegalArgumentException.class, () -> run(database, sql));
    }

    @Test void singleTableFilterRunsOnThatScan() {
        Database database = seeded();
        List<String> lines = explain(database, "SELECT people.name, orders.item " + JOIN + " WHERE orders.item = 'pen'");
        int scan = lineContaining(lines, "Scan orders");
        int filter = lineContaining(lines, "Filter orders.item = 'pen'");
        int join = joinStep(lines);
        assertTrue(scan >= 0 && scan < filter && filter < join, lines::toString);

        List<String> unqualified = explain(database, "SELECT people.name, orders.item " + JOIN + " WHERE item = 'pen'");
        assertTrue(lineContaining(unqualified, "Scan orders") < lineContaining(unqualified, "Filter item = 'pen'"));
        assertTrue(lineContaining(unqualified, "Filter item = 'pen'") < joinStep(unqualified));
    }

    @Test void mixedPredicateStaysAboveTheJoin() {
        Database database = seeded();
        List<String> both = explain(database,
                "SELECT people.name, orders.item " + JOIN + " WHERE people.name = orders.item");
        assertTrue(joinStep(both) < lineContaining(both, "Filter people.name = orders.item"), both::toString);

        List<String> mixedOr = explain(database,
                "SELECT people.name, orders.item " + JOIN + " WHERE orders.item = 'pen' OR people.name = 'Ada'");
        assertTrue(joinStep(mixedOr)
                < lineContaining(mixedOr, "Filter orders.item = 'pen' OR people.name = 'Ada'"), mixedOr::toString);
    }

    @Test void indexNestedLoopRequiresCreateIndex() {
        Database database = seeded();
        assertTrue(database.index("orders", "person_id").isEmpty());
        String sql = "SELECT * " + JOIN;
        assertTrue(explain(database, sql).stream().noneMatch(line -> line.startsWith("Index nested loop")));

        createIndex(database, "CREATE INDEX person_idx ON orders (person_id)");
        assertTrue(database.index("orders", "person_id").isPresent());
        assertTrue(explain(database, sql).stream().anyMatch(line -> line.startsWith("Index nested loop")));
    }

    @Test void inequalityOperatorsAreNestedLoopOnly() {
        Database database = inequalityTables();
        createIndex(database, "CREATE INDEX person_idx ON orders (person_id)");
        assertRows(database, "<", List.of(new Row(List.of("Ada", "pen")), new Row(List.of("Ada", "cap"))));
        assertRows(database, ">", List.of(new Row(List.of("Bea", "pen")), new Row(List.of("Bea", "cap")),
                new Row(List.of("Bea", "ink"))));
        assertRows(database, "<=", List.of(new Row(List.of("Ada", "pen")), new Row(List.of("Ada", "cap")),
                new Row(List.of("Ada", "ink"))));
        assertRows(database, ">=", List.of(new Row(List.of("Bea", "pen")), new Row(List.of("Bea", "cap")),
                new Row(List.of("Bea", "ink")), new Row(List.of("Ada", "ink"))));
        List<Row> notEqual = List.of(new Row(List.of("Ada", "pen")), new Row(List.of("Ada", "cap")),
                new Row(List.of("Bea", "pen")), new Row(List.of("Bea", "cap")), new Row(List.of("Bea", "ink")));
        assertRows(database, "!=", notEqual);
        assertRows(database, "<>", notEqual);

        List<String> lines = explain(database, "SELECT people.name FROM people JOIN orders ON people.id < orders.person_id");
        assertEquals("plan | est. cost (equiv. row reads)", lines.get(0));
        assertTrue(lines.get(1).contains("(chosen)") && lines.get(1).contains(" | "), lines::toString);
        assertTrue(lines.get(2).startsWith("1. Scan people"), lines::toString);
        assertCostsAlign(lines);
        assertEquals(1, lines.stream().filter(line -> line.startsWith("Nested loop")).count());
        assertTrue(lines.stream().noneMatch(line -> line.startsWith("Hash join")
                || line.startsWith("Index nested loop") || line.startsWith("Merge join")));

        Database empty = new Database();
        run(empty, "CREATE TABLE people (id INTEGER, name TEXT)");
        run(empty, "CREATE TABLE orders (id INTEGER, person_id INTEGER, item TEXT)");
        Table none = run(empty, "SELECT people.name, orders.item FROM people JOIN orders ON people.id > orders.person_id");
        assertEquals(List.of(new Column("name", ColumnType.TEXT), new Column("item", ColumnType.TEXT)), none.schema());
        assertTrue(none.rows().isEmpty());
    }

    private static void assertRows(Database database, String operator, List<Row> expected) {
        Table result = run(database, "SELECT people.name, orders.item FROM people JOIN orders ON people.id "
                + operator + " orders.person_id");
        assertEquals(sorted(expected), sorted(result), operator);
        assertTrue(result.rows().stream().noneMatch(row ->
                row.values().contains("NullPerson") || row.values().contains("ghost")), operator);
    }

    private static void assertSameRows(Database database, String sql) {
        Table cost = run(database, sql);
        Table nested = new SimpleEvaluator().evaluate(new SimplePlanner().plan(parse(sql), database), database);
        assertEquals(sorted(nested), sorted(cost));
    }

    /** People 1..5 plus a NULL, and two orders for Ada, so a hash join has duplicates and NULL keys. */
    private static Database hashSizedNulls() {
        Database database = new Database();
        List<Row> people = new ArrayList<>();
        people.add(new Row(List.of(1L, "Ada")));
        people.add(new Row(List.of(2L, "Lin")));
        people.add(new Row(List.of(3L, "Bea")));
        people.add(new Row(List.of(4L, "Cy")));
        people.add(new Row(List.of(5L, "Di")));
        people.add(nullPerson());
        database.addTable("people", peopleTable(people));
        database.addTable("orders", ordersTable(List.of(
                new Row(List.of(10L, 1L, "pen")),
                new Row(List.of(11L, 1L, "ink")),
                new Row(List.of(12L, 2L, "cap")),
                new Row(List.of(13L, 9L, "mug")),
                new Row(List.of(14L, NullValue.INSTANCE, "ghost")),
                new Row(List.of(15L, 8L, "clip")))));
        return database;
    }

    /** 30.0 and 30 must land in one hash bucket, and person 1 has two orders. */
    private static Database numericKeys() {
        Database database = new Database();
        List<Row> people = new ArrayList<>();
        people.add(new Row(List.of(30.0, "Thirty")));
        for (long id = 1; id <= 7; id++) people.add(new Row(List.of(id, "p" + id)));
        database.addTable("people", peopleTable(people));
        database.addTable("orders", ordersTable(List.of(
                new Row(List.of(1L, 30L, "match")),
                new Row(List.of(2L, 1L, "a")),
                new Row(List.of(3L, 1L, "b")),
                new Row(List.of(4L, 9L, "c")),
                new Row(List.of(5L, 10L, "d")),
                new Row(List.of(6L, 11L, "e")),
                new Row(List.of(7L, 12L, "f")),
                new Row(List.of(8L, 13L, "g")))));
        return database;
    }

    private static Database inequalityTables() {
        Database database = new Database();
        database.addTable("people", peopleTable(List.of(
                new Row(List.of(1L, "Ada")),
                new Row(List.of(3L, "Bea")),
                nullPerson())));
        database.addTable("orders", ordersTable(List.of(
                new Row(List.of(10L, 2L, "pen")),
                new Row(List.of(13L, 2L, "cap")),
                new Row(List.of(11L, 1L, "ink")),
                new Row(List.of(12L, NullValue.INSTANCE, "ghost")))));
        return database;
    }

    private static Row nullPerson() {
        return new Row(List.of(NullValue.INSTANCE, "NullPerson"));
    }

    /** {@code people} rows and {@code orders} rows. Order i references person {@code i % people} when people is smaller. */
    private static Database peopleAndOrders(int people, int orders) {
        Database database = new Database();
        List<Row> personRows = new ArrayList<>();
        for (long id = 0; id < people; id++) personRows.add(new Row(List.of(id, "p" + id)));
        List<Row> orderRows = new ArrayList<>();
        for (long id = 0; id < orders; id++) {
            orderRows.add(new Row(List.of(id, people == 0 ? 0L : id % people, "item" + id)));
        }
        database.addTable("people", peopleTable(personRows));
        database.addTable("orders", ordersTable(orderRows));
        return database;
    }

    /** People of {@code people} rows, and orders whose item alternates pen and ink. */
    private static Database ordersWithTwoItems(int people, int orders) {
        Database database = peopleAndOrders(people, orders);
        List<Row> orderRows = new ArrayList<>();
        for (long id = 0; id < orders; id++) {
            orderRows.add(new Row(List.of(id, 0L, id % 2 == 0 ? "pen" : "ink")));
        }
        database.addTable("orders", ordersTable(orderRows));
        return database;
    }

    private static Database seeded() {
        Database database = new Database();
        run(database, "CREATE TABLE people (id INTEGER, name TEXT)");
        run(database, "CREATE TABLE orders (id INTEGER, person_id INTEGER, item TEXT)");
        run(database, "INSERT INTO people (id, name) VALUES (1, 'Ada'), (2, 'Lin'), (3, 'Bea')");
        run(database, "INSERT INTO orders (id, person_id, item) VALUES (10, 1, 'pen'), (11, 1, 'ink'), (12, 2, 'cap'), (13, 99, 'orphan')");
        return database;
    }

    private static Table peopleTable(List<Row> rows) {
        return new Table(List.of(new Column("id", ColumnType.INTEGER), new Column("name", ColumnType.TEXT)), rows);
    }

    private static Table ordersTable(List<Row> rows) {
        return new Table(List.of(new Column("id", ColumnType.INTEGER), new Column("person_id", ColumnType.INTEGER),
                new Column("item", ColumnType.TEXT)), rows);
    }

    private static void createIndex(Database database, String sql) {
        new SimpleEvaluator().evaluate(new CostBasedPlanner().plan(parse(sql), database), database);
    }

    private static Table run(Database database, String sql) {
        return new SimpleEvaluator().evaluate(new CostBasedPlanner().plan(parse(sql), database), database);
    }

    private static Plan plan(Database database, String sql) {
        return new CostBasedPlanner().plan(parse(sql), database);
    }

    private static List<String> explain(Database database, String sql) {
        return run(database, "EXPLAIN " + sql).rows().stream().map(row -> (String) row.valueAt(0)).toList();
    }

    private static String chosen(Plan plan) {
        return findJoin(plan).candidates().stream().filter(JoinCandidate::chosen).findFirst().orElseThrow().label();
    }

    private static JoinPlan findJoin(Plan plan) {
        if (plan instanceof JoinPlan join) return join;
        if (plan instanceof ProjectPlan project) return findJoin(project.input());
        if (plan instanceof FilterPlan filter) return findJoin(filter.input());
        if (plan instanceof SortPlan sort) return findJoin(sort.input());
        if (plan instanceof DistinctPlan distinct) return findJoin(distinct.input());
        if (plan instanceof LimitPlan limit) return findJoin(limit.input());
        if (plan instanceof ExplainPlan explain) return findJoin(explain.input());
        throw new AssertionError(plan.getClass().getSimpleName());
    }

    /** Each plan lines its [cost] up on its own; the next plan starts over. */
    private static void assertCostsAlign(List<String> lines) {
        int column = -1;
        for (String line : lines) {
            if (!line.matches("\\d+\\. .*")) {
                column = -1;
                continue;
            }
            int bracket = line.lastIndexOf(" [");
            if (column < 0) column = bracket;
            else assertEquals(column, bracket, line);
        }
    }

    private static int lineContaining(List<String> lines, String text) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(text)) return i;
        }
        return -1;
    }

    /** The first step that pairs rows: nested loop, hash build, or index lookup. */
    private static int joinStep(List<String> lines) {
        int best = -1;
        for (String marker : List.of("Match ", "Build hash table", "Look up ")) {
            int at = lineContaining(lines, marker);
            if (at >= 0 && (best < 0 || at < best)) best = at;
        }
        return best;
    }

    private static List<Row> sorted(Table table) { return sorted(table.rows()); }

    private static List<Row> sorted(List<Row> rows) {
        return rows.stream().sorted(Comparator.comparing(Row::toString)).toList();
    }

    private static AstNode parse(String sql) { return new JSqlParserAdapter().parse(sql); }
}
