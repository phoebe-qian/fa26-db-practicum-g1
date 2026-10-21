package dbms;

import dbms.data.Column;
import dbms.data.Database;
import dbms.data.Row;
import dbms.data.Table;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExplainTest {
    private final JSqlParserAdapter parser = new JSqlParserAdapter();
    private final SimplePlanner planner = new SimplePlanner();
    private final SimpleEvaluator evaluator = new SimpleEvaluator();

    @Test void explainsFilteredSelectInsteadOfReturningDataRows() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")),
                List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L)))));

        Table result = evaluator.evaluate(planner.plan(parser.parse(
                "EXPLAIN SELECT name FROM data WHERE age > 21;")), database);

        assertEquals(List.of(new Column("plan")), result.schema());
        assertEquals(List.of(
                new Row(List.of("Scan data: est cost 2 rows")),
                new Row(List.of("Filter age > 21: est cost 2.5 rows")),
                new Row(List.of("Project: name"))), result.rows());
        assertEquals(List.of(new Row(List.of("Ada"))), evaluator.evaluate(planner.plan(parser.parse(
                "SELECT name FROM data WHERE age > 21")), database).rows());
    }

    @Test void explainDoesNotScanOrEvaluateTheQuery() {
        Database database = new Database();
        String query = "SELECT name FROM data WHERE age > 21";
        assertThrows(IllegalArgumentException.class,
                () -> evaluator.evaluate(planner.plan(parser.parse(query)), database));
        Table result = evaluator.evaluate(planner.plan(parser.parse("EXPLAIN " + query)), database);
        assertEquals(List.of(
                new Row(List.of("Scan data")),
                new Row(List.of("Filter age > 21")),
                new Row(List.of("Project: name"))), result.rows());

        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")),
                List.of(new Row(List.of("Ada", "not a number")))));
        assertThrows(IllegalArgumentException.class,
                () -> evaluator.evaluate(planner.plan(parser.parse(query)), database));
        Table priced = evaluator.evaluate(planner.plan(parser.parse("EXPLAIN " + query)), database);
        assertEquals(List.of(
                new Row(List.of("Scan data: est cost 1 rows")),
                new Row(List.of("Filter age > 21: est cost 1.25 rows")),
                new Row(List.of("Project: name"))), priced.rows());
    }

    @Test void explainsDistinctAndRejectsUnsupportedQueriesAndOptions() {
        Table result = evaluator.evaluate(planner.plan(parser.parse(
                "EXPLAIN SELECT DISTINCT name FROM data")), new Database());
        assertTrue(result.toString().contains("Project: name"));
        assertTrue(result.toString().contains("Distinct"));
        for (String sql : List.of("EXPLAIN SELECT * FROM data LIMIT 1",
                "EXPLAIN SELECT * FROM data ORDER BY age", "EXPLAIN SELECT * FROM data LEFT JOIN other ON data.age = other.age",
                "EXPLAIN ANALYZE SELECT * FROM data")) {
            assertThrows(IllegalArgumentException.class, () -> planner.plan(parser.parse(sql)), sql);
        }
    }
}
