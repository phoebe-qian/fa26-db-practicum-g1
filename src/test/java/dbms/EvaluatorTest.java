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
}
