package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JoinTest {
    @ParameterizedTest
    @CsvSource({
            "=, bx by cx cy",
            "<, ax ay az bz cz",
            ">, dx dy dz",
            "<=, ax ay az bx by bz cx cy cz",
            ">=, bx by cx cy dx dy dz",
            "!=, ax ay az bz cz dx dy dz"
    })
    void comparisonsPreserveDuplicateMatches(String operator, String matches) {
        Database db = new Database();
        run(db, "CREATE TABLE a (value INTEGER, label TEXT)");
        run(db, "CREATE TABLE b (value INTEGER, label TEXT)");
        run(db, "INSERT INTO a VALUES (1, 'a'), (2, 'b'), (2, 'c'), (4, 'd'), (NULL, 'null-left')");
        run(db, "INSERT INTO b VALUES (2, 'x'), (2, 'y'), (3, 'z'), (NULL, 'null-right')");

        Table result = run(db, "SELECT a.label, b.label FROM a JOIN b ON a.value "
                + operator + " b.value ORDER BY a.label, b.label");

        List<Row> expected = Arrays.stream(matches.split(" "))
                .map(pair -> new Row(List.of(pair.substring(0, 1), pair.substring(1))))
                .toList();
        assertEquals(expected, result.rows());
    }

    @ParameterizedTest
    @CsvSource({"=, 1, 2", "<, 3, 2", ">, 1, 2", "<=, 3, 2", ">=, 1, 2", "!=, 2, 2"})
    void comparisonsDropUnmatchedRows(String operator, int left, int right) {
        Database db = new Database();
        run(db, "CREATE TABLE a (value INTEGER)");
        run(db, "CREATE TABLE b (value INTEGER)");
        run(db, "INSERT INTO a VALUES (" + left + ")");
        run(db, "INSERT INTO b VALUES (" + right + ")");

        assertTrue(run(db, "SELECT * FROM a JOIN b ON a.value " + operator + " b.value").rows().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"=", "<", ">", "<=", ">=", "!="})
    void comparisonsWithEmptyInputsPreserveSchema(String operator) {
        for (String populated : List.of("neither", "a", "b")) {
            Database db = new Database();
            run(db, "CREATE TABLE a (value INTEGER)");
            run(db, "CREATE TABLE b (value INTEGER)");
            if (!populated.equals("neither")) run(db, "INSERT INTO " + populated + " VALUES (2)");

            Table result = run(db, "SELECT * FROM a JOIN b ON a.value " + operator + " b.value");

            assertTrue(result.rows().isEmpty(), populated);
            assertEquals(List.of(new Column("a.value", ColumnType.INTEGER),
                    new Column("b.value", ColumnType.INTEGER)), result.schema());
        }
    }

    private static Table run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
    }

    private static Database seeded() {
        Database db = new Database();
        run(db, "CREATE TABLE people (id INTEGER, name TEXT)");
        run(db, "CREATE TABLE orders (id INTEGER, person_id INTEGER, item TEXT)");
        run(db, "INSERT INTO people (id, name) VALUES (1, 'Ada'), (2, 'Lin'), (3, 'Bea')");
        run(db, "INSERT INTO orders (id, person_id, item) VALUES (10, 1, 'pen'), (11, 1, 'ink'), (12, 2, 'cap'), (13, 99, 'orphan')");
        return db;
    }

    @Test void joinsOnEquality() {
        Table result = run(seeded(),
                "SELECT people.name, orders.item FROM people JOIN orders ON people.id = orders.person_id");
        assertEquals(List.of(new Column("name", ColumnType.TEXT), new Column("item", ColumnType.TEXT)), result.schema());
        assertEquals(List.of(new Row(List.of("Ada", "pen")), new Row(List.of("Ada", "ink")),
                new Row(List.of("Lin", "cap"))), result.rows());
    }

    @Test void dropsRowsWithoutAMatch() {   // Bea has no orders; the orphan order has no person
        Table result = run(seeded(), "SELECT name, item FROM people INNER JOIN orders ON people.id = orders.person_id");
        assertEquals(3, result.rows().size());
        assertTrue(result.rows().stream().noneMatch(r -> r.values().contains("Bea") || r.values().contains("orphan")));
    }

    @Test void nameCollision() {
        Table result = run(seeded(), "SELECT * FROM people JOIN orders ON people.id = orders.person_id");

        assertEquals(
                List.of(
                        new Column("people.id", ColumnType.INTEGER),
                        new Column("people.name", ColumnType.TEXT),
                        new Column("orders.id", ColumnType.INTEGER),
                        new Column("orders.person_id", ColumnType.INTEGER),
                        new Column("orders.item", ColumnType.TEXT)
                ),
                result.schema()
        );

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT id FROM people JOIN orders ON people.id = orders.person_id")
        );

        assertTrue(exception.getMessage().contains("Ambiguous"));
    }

    @Test void whereAfterJoin() {
        Table result = run(seeded(),
                "SELECT people.name, orders.item FROM people JOIN orders " +
                        "ON people.id = orders.person_id WHERE orders.item = 'ink'");

        assertEquals(
                List.of(
                        new Column("name", ColumnType.TEXT),
                        new Column("item", ColumnType.TEXT)
                ),
                result.schema()
        );
        assertEquals(
                List.of(new Row(List.of("Ada", "ink"))),
                result.rows()
        );
    }

    @Test void nullKeysDoNotMatch() {
        Database db = seeded();

        run(db, "INSERT INTO people (id, name) VALUES (NULL, 'NullPerson')");
        run(db, "INSERT INTO orders (id, person_id, item) VALUES (14, NULL, 'null-order')");

        Table result = run(db,
                "SELECT people.name, orders.item FROM people JOIN orders " +
                        "ON people.id = orders.person_id");

        assertEquals(3, result.rows().size());
        assertTrue(result.rows().stream()
                .noneMatch(r -> r.values().contains("NullPerson")
                        || r.values().contains("null-order")));
    }

    @Test void emptyTablePreservesSchemaAndUnknownOnColumnThrows() {
        Database db = new Database();

        run(db, "CREATE TABLE people (id INTEGER, name TEXT)");
        run(db, "CREATE TABLE orders (id INTEGER, person_id INTEGER, item TEXT)");

        Table result = run(db,
                "SELECT people.name, orders.item FROM people JOIN orders " +
                        "ON people.id = orders.person_id");

        assertEquals(
                List.of(
                        new Column("name", ColumnType.TEXT),
                        new Column("item", ColumnType.TEXT)
                ),
                result.schema()
        );
        assertTrue(result.rows().isEmpty());

        assertThrows(
                IllegalArgumentException.class,
                () -> run(db,
                        "SELECT * FROM people JOIN orders ON people.unknown = orders.person_id")
        );
    }

    @Test void explainShowsJoinPlan() {
        Database db = seeded();

        Table result = run(db,
                "EXPLAIN SELECT * FROM people JOIN orders " +
                        "ON people.id = orders.person_id");

        String output = result.toString();

        assertTrue(output.contains("Scan people"), () -> "Unexpected EXPLAIN output: " + output);
        assertTrue(output.contains("Scan orders"), () -> "Unexpected EXPLAIN output: " + output);
        assertTrue(output.contains("Join: people.id = orders.person_id"), () -> "Unexpected EXPLAIN output: " + output);
    }

    @Test void unknownQualifierThrows() {
        assertThrows(
                IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT * FROM people JOIN orders ON x.id = orders.person_id")
        );
    }

    @Test void rejectsUnsupportedSql() {
        List<String> rejectedSql = List.of(
            // Multiple joins
            "SELECT * FROM people JOIN orders ON people.id = orders.person_id " +
                    "JOIN people p ON orders.person_id = p.id",

            // Unsupported join types
            "SELECT * FROM people CROSS JOIN orders",
            "SELECT * FROM people NATURAL JOIN orders",
            "SELECT * FROM people, orders",

            // USING instead of ON
            "SELECT * FROM people JOIN orders USING (id)",

            // Non-table right-hand side
            "SELECT * FROM people JOIN (SELECT * FROM orders) o ON people.id = o.id",

            // Table aliases
            "SELECT * FROM people p JOIN orders ON p.id = orders.person_id",
            "SELECT * FROM people JOIN orders o ON people.id = o.person_id",

            // Self-joins
            "SELECT * FROM people JOIN people ON people.id = people.id",

            // Missing ON condition
            "SELECT * FROM people JOIN orders",

            // Invalid ON conditions
            "SELECT * FROM people JOIN orders ON people.id = 1",
            "SELECT * FROM people JOIN orders ON people.id = orders.person_id AND people.name = orders.item",

            // Qualified wildcard projection is unsupported
            "SELECT people.* FROM people JOIN orders ON people.id = orders.person_id",

            // still unsupported:
            "SELECT * FROM people LEFT JOIN orders USING (id)",
            "SELECT * FROM people NATURAL LEFT JOIN orders",
            "SELECT * FROM people LEFT SEMI JOIN orders ON people.id = orders.person_id",
            "SELECT * FROM people LEFT JOIN orders",
            "SELECT * FROM people LEFT JOIN orders ON people.id = 1"
        );

        JSqlParserAdapter parser = new JSqlParserAdapter();

        for (String sql : rejectedSql) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> parser.parse(sql),
                    "Expected rejection for SQL: " + sql
            );
        }
    }
}
