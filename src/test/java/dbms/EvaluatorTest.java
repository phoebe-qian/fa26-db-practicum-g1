package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EvaluatorTest {
    @Test void distinctRemovesDuplicatesAfterProjection() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")),
                List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L)),
                        new Row(List.of("Ada", 40L)))));
        var ast = new JSqlParserAdapter().parse("SELECT DISTINCT name FROM data");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
        assertEquals(List.of(new Row(List.of("Ada")), new Row(List.of("Lin"))), result.rows());
    }

    @Test void filtersRowsForInitialQuery() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")),
                List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L)))));
        var ast = new JSqlParserAdapter().parse("SELECT * FROM data WHERE age > 21");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
        assertEquals(List.of(new Row(List.of("Ada", 30L))), result.rows());
    }

    @Test void filtersBooleanWhere() {
        Database database = people();
        assertRows(database, "SELECT * FROM data WHERE age > 21 AND age < 40",
                row("Ada", 30L), row("Di", 25L));
        assertRows(database, "SELECT * FROM data WHERE age < 21 OR age >= 40",
                row("Lin", 20L), row("Cy", 40L));
        assertRows(database, "SELECT * FROM data WHERE NOT age > 21",
                row("Lin", 20L), row("Bea", 21L));
        assertRows(database, "SELECT * FROM data WHERE age BETWEEN 21 AND 30",
                row("Ada", 30L), row("Bea", 21L), row("Di", 25L));
        assertRows(database, "SELECT * FROM data WHERE age NOT BETWEEN 21 AND 30",
                row("Lin", 20L), row("Cy", 40L));
        assertRows(database, "SELECT * FROM data WHERE age > 21 AND NOT (age >= 30)",
                row("Di", 25L));
        assertRows(database, "SELECT * FROM data WHERE age BETWEEN 30 AND 21");
    }

    @Test void rejectsNonBooleanOperands() {
        var ast = new JSqlParserAdapter().parse("SELECT * FROM data WHERE name AND age > 21");
        assertThrows(IllegalArgumentException.class,
                () -> new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), people()));
    }

    private Database people() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")), List.of(
                row("Ada", 30L), row("Lin", 20L), row("Bea", 21L), row("Di", 25L), row("Cy", 40L))));
        return database;
    }

    private Row row(String name, long age) {
        return new Row(List.of(name, age));
    }

    private void assertRows(Database database, String sql, Row... expected) {
        var ast = new JSqlParserAdapter().parse(sql);
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
        assertEquals(List.of(expected), result.rows());
    }

    private static Table run(Table table, String sql) {
        Database database = new Database();
        database.addTable("data", table);
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
    }

    private static final Table PEOPLE = new Table(List.of(new Column("name"), new Column("age")),
            List.of(new Row(List.of("Ada", 30L)),
                    new Row(List.of("Lin", 20L)),
                    new Row(List.of("Nobody", NullValue.INSTANCE))));

    @Test void nullIsNotGreaterThanValue() {
        Table result = run(PEOPLE, "SELECT * FROM data WHERE age > 21");
        assertEquals(List.of(new Row(List.of("Ada", 30L))), result.rows());
    }

    @Test void nullIsNotUnequalToValue() {
        // the surprising SQL rule: NULL != 30 is not true, so Nobody is excluded
        Table result = run(PEOPLE, "SELECT * FROM data WHERE age != 30");
        assertEquals(List.of(new Row(List.of("Lin", 20L))), result.rows());
    }

    @Test void nullEqualsNullIsNotTrue() {
        Table table = new Table(List.of(new Column("a"), new Column("b")),
                List.of(new Row(List.of(NullValue.INSTANCE, NullValue.INSTANCE)),
                        new Row(List.of(1L, 1L))));
        Table result = run(table, "SELECT * FROM data WHERE a = b");
        assertEquals(List.of(new Row(List.of(1L, 1L))), result.rows());
    }

    @Test void booleanWhereTreatsNullAsUnknown() {
        Row nobody = new Row(List.of("Nobody", NullValue.INSTANCE));
        // Unknown is not true, so a null age is dropped. NOT unknown stays unknown (it is not true).
        assertEquals(List.of(new Row(List.of("Ada", 30L))),
                run(PEOPLE, "SELECT * FROM data WHERE age > 21 AND age < 40").rows());
        assertEquals(List.of(new Row(List.of("Lin", 20L))),
                run(PEOPLE, "SELECT * FROM data WHERE age < 21 OR age > 40").rows());
        assertEquals(List.of(new Row(List.of("Lin", 20L))),
                run(PEOPLE, "SELECT * FROM data WHERE NOT age > 21").rows());
        assertEquals(List.of(new Row(List.of("Ada", 30L))),
                run(PEOPLE, "SELECT * FROM data WHERE age BETWEEN 21 AND 40").rows());
        // Unknown OR true is true, so the null-age row is kept when the other side matches.
        assertEquals(List.of(new Row(List.of("Ada", 30L)), nobody),
                run(PEOPLE, "SELECT * FROM data WHERE age > 21 OR name = 'Nobody'").rows());
    }

    @Test void ordersRowsAscendingByDefault() {
        assertRows(people(), "SELECT * FROM data ORDER BY age",
                row("Lin", 20L),
                row("Bea", 21L),
                row("Di", 25L),
                row("Ada", 30L),
                row("Cy", 40L));
    }

    @Test void ordersRowsDescending() {
        assertRows(people(), "SELECT * FROM data ORDER BY age DESC",
                row("Cy", 40L),
                row("Ada", 30L),
                row("Di", 25L),
                row("Bea", 21L),
                row("Lin", 20L));
    }

    @Test void ordersRowsByMultipleKeys() {
        Database database = new Database();
        database.addTable("data", new Table(
                List.of(new Column("name"), new Column("age")),
                List.of(
                        row("Bob", 25L),
                        row("Ada", 30L),
                        row("Grace", 25L),
                        row("Lin", 20L)
                )));

        assertRows(database, "SELECT * FROM data ORDER BY age ASC, name DESC",
                row("Lin", 20L),
                row("Grace", 25L),
                row("Bob", 25L),
                row("Ada", 30L));
    }

    @Test void sortsBeforeProjectionWhenOrderColumnIsNotSelected() {
        assertRows(people(), "SELECT name FROM data ORDER BY age",
                new Row(List.of("Lin")),
                new Row(List.of("Bea")),
                new Row(List.of("Di")),
                new Row(List.of("Ada")),
                new Row(List.of("Cy")));
    }

    @Test void groupsAndAggregatesRowsThenHavingDropsAGroup() {
        Table table = new Table(List.of(new Column("city"), new Column("age")), List.of(
                new Row(List.of("Boston", 20L)),
                new Row(List.of("Boston", 40L)),
                new Row(List.of("Boston", NullValue.INSTANCE)),
                new Row(List.of("NYC", 20L)),
                new Row(List.of("NYC", 30L)),
                new Row(List.of("Seattle", 50L))));

        Table result = run(table,
                "SELECT city, COUNT(*), COUNT(age), SUM(age), AVG(age), MIN(age), MAX(age) "
                        + "FROM data GROUP BY city HAVING AVG(age) > 25 ORDER BY city");

        assertEquals(List.of(
                new Row(List.of("Boston", 3L, 2L, 60L, 30.0, 20L, 40L)),
                new Row(List.of("Seattle", 1L, 1L, 50L, 50.0, 50L, 50L))
        ), result.rows());
    }

    @Test void globalAggregateReturnsOneRowForEmptyInput() {
        Table empty = new Table(List.of(new Column("age")), List.of());

        assertEquals(List.of(new Row(List.of(0L))),
                run(empty, "SELECT COUNT(*) FROM data").rows());
    }
}
