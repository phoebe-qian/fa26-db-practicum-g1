package dbms;

import dbms.data.*;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NameValidationTest {
    private static Database database(List<Row> rows) {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")), rows));
        return database;
    }

    private static String error(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        return assertThrows(IllegalArgumentException.class, () -> new SimplePlanner().plan(ast, database)).getMessage();
    }

    @Test void rejectsUnknownTableBeforeEvaluation() {
        Database full = database(List.of(new Row(List.of("Ada", 30L))));
        for (Database database : List.of(full, database(List.of()))) {
            assertEquals("Table \"nope\" does not exist", error(database, "SELECT * FROM nope"));
            assertEquals("Table \"nope\" does not exist", error(database, "SELECT * FROM nope WHERE age > 1"));
            assertEquals("Table \"nope\" does not exist", error(database, "SELECT * FROM nope WHERE age = 1"));
        }
    }

    @Test void rejectsUnknownColumnOnEmptyAndNonEmptyTables() {
        Database full = database(List.of(new Row(List.of("Ada", 30L))));
        for (Database database : List.of(full, database(List.of()))) {
            assertEquals("Column \"nope\" is not in table \"data\"", error(database, "SELECT nope FROM data"));
            assertEquals("Column \"nope\" is not in table \"data\"", error(database, "SELECT name, nope FROM data"));
            assertEquals("Column \"nope\" is not in table \"data\"", error(database, "SELECT * FROM data WHERE nope = 1"));
            assertEquals("Column \"nope\" is not in table \"data\"", error(database, "SELECT * FROM data WHERE nope > 1"));
        }
    }

    @Test void findsUnknownColumnsInsideBooleanNotAndBetween() {
        Database database = database(List.of());
        for (String where : List.of("age > 1 AND nope = 2", "age > 1 OR nope = 2", "NOT nope = 2",
                "nope BETWEEN 1 AND 2", "age BETWEEN nope AND 2", "age BETWEEN 1 AND nope",
                "age > 1 AND NOT (age < 9 OR nope = 2)")) {
            assertEquals("Column \"nope\" is not in table \"data\"", error(database, "SELECT * FROM data WHERE " + where), where);
        }
    }

    @Test void acceptsKnownNamesInAnyCase() {
        Database database = database(List.of());
        var planner = new SimplePlanner();
        for (String sql : List.of("SELECT * FROM data", "SELECT NAME, Age FROM DATA WHERE AGE BETWEEN 1 AND 9",
                "SELECT DISTINCT name FROM data WHERE NOT age = 1 OR name = 'x'")) {
            assertDoesNotThrow(() -> planner.plan(new JSqlParserAdapter().parse(sql), database), sql);
        }
    }
}
