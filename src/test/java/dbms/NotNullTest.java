package dbms;

import dbms.data.Database;
import dbms.data.Table;
import dbms.data.Row;
import dbms.data.NullValue;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NotNullTest {
    @TempDir Path directory;

    private static Table run(Database database, String sql) {
        return new SimpleEvaluator().evaluate(
                new SimplePlanner().plan(new JSqlParserAdapter().parse(sql), database), database);
    }

    private static void rejectUnchanged(Database database, String sql) {
        var before = database.capture();
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class, () -> run(database, sql), sql);
        assertTrue(error.getMessage().contains("NOT NULL"));
        assertEquals(before, database.capture(), sql);
    }

    @Test void successfulWritesAndNullableColumns() throws Exception {
        try (Database database = new Database()) {
            run(database, "CREATE TABLE people (id INT NOT NULL, name TEXT)");
            run(database, "INSERT INTO people VALUES (1, NULL)");
            run(database, "INSERT INTO people (id) VALUES (2)");
            run(database, "INSERT INTO people VALUES (3, 'Ada')");
            run(database, "UPDATE people SET id = 4 WHERE id = 3");
            run(database, "UPDATE people SET name = NULL WHERE id = 4");

            assertEquals(List.of(
                            new Row(List.of(1L, NullValue.INSTANCE)),
                            new Row(List.of(2L, NullValue.INSTANCE)),
                            new Row(List.of(4L, NullValue.INSTANCE))),
                    run(database, "SELECT * FROM people").rows());

            // NOT NULL does not require unique values.
            run(database, "INSERT INTO people VALUES (1, 'Lin')");
            assertEquals(4, run(database, "SELECT * FROM people").rows().size());
        }
    }

    @Test void rejectsNullWritesAtomicallyInMemoryAndOnPages() throws Exception {
        try (Database memory = new Database(); Database pages = Database.temporary(1)) {
            for (Database database : new Database[] {memory, pages}) {
                run(database, "CREATE TABLE people (id INT NOT NULL, backup INT)");
                run(database, "INSERT INTO people VALUES (1, 10), (2, NULL)");

                rejectUnchanged(database, "INSERT INTO people VALUES (NULL, 20)");
                rejectUnchanged(database, "INSERT INTO people (backup) VALUES (20)");
                rejectUnchanged(database, "UPDATE people SET id = NULL WHERE id = 1");

                rejectUnchanged(database,
                        "INSERT INTO people VALUES (3, 30), (NULL, 40)");

                rejectUnchanged(database, "UPDATE people SET id = backup");

                assertEquals(List.of(
                                new Row(List.of(1L, 10L)),
                                new Row(List.of(2L, NullValue.INSTANCE))),
                        run(database, "SELECT * FROM people").rows());

                // An UPDATE matching no rows does not violate the constraint.
                run(database, "UPDATE people SET id = NULL WHERE id = 99");
            }
        }
    }

    @Test void nullPredicatesAndComparisonsStillWork() throws Exception {
        try (Database database = new Database()) {
            run(database, "CREATE TABLE people (id INT NOT NULL, name TEXT)");
            run(database, "INSERT INTO people VALUES (1, NULL), (2, 'Ada')");

            assertEquals(List.of(new Row(List.of(1L))),
                    run(database, "SELECT id FROM people WHERE name IS NULL").rows());

            assertEquals(List.of(new Row(List.of(2L))),
                    run(database, "SELECT id FROM people WHERE name IS NOT NULL").rows());

            assertTrue(run(database, "SELECT * FROM people WHERE name = NULL").rows().isEmpty());
            assertTrue(run(database, "SELECT * FROM people WHERE name != NULL").rows().isEmpty());
            assertTrue(run(database, "SELECT * FROM people WHERE id IS NULL").rows().isEmpty());
        }
    }

    @Test void rollbackRestoresRowsAndNullability() throws Exception {
        try (Database database = Database.temporary(1)) {
            run(database, "CREATE TABLE people (id INT NOT NULL, name TEXT)");
            run(database, "INSERT INTO people VALUES (1, NULL)");
            var before = database.capture();

            run(database, "BEGIN");
            run(database, "UPDATE people SET id = 2");
            rejectUnchanged(database, "UPDATE people SET id = NULL");
            run(database, "CREATE TABLE temporary (id INT NOT NULL)");
            rejectUnchanged(database, "INSERT INTO temporary VALUES (NULL)");
            run(database, "ROLLBACK");

            assertEquals(before, database.capture());
            assertTrue(database.log().isEmpty());
            rejectUnchanged(database, "INSERT INTO people VALUES (NULL, 'Ada')");

            run(database, "CREATE TABLE temporary (id INT)");
            run(database, "INSERT INTO temporary VALUES (NULL)");
            assertEquals(1, run(database, "SELECT * FROM temporary WHERE id IS NULL").rows().size());

            run(database, "BEGIN");
            run(database, "CREATE TABLE committed (id INT NOT NULL)");
            run(database, "COMMIT");

            rejectUnchanged(database, "INSERT INTO committed VALUES (NULL)");
        }
    }

    @Test void notNullWorksWithOtherConstraints() throws Exception {
        try (Database database = new Database()) {
            run(database, "CREATE TABLE parents (id INT NOT NULL PRIMARY KEY)");
            run(database, "CREATE TABLE child (pid INT NOT NULL REFERENCES parents(id))");
            run(database, "INSERT INTO parents VALUES (1)");
            run(database, "INSERT INTO child VALUES (1)");

            rejectUnchanged(database, "INSERT INTO child VALUES (NULL)");

            assertThrows(IllegalArgumentException.class,
                    () -> run(database, "INSERT INTO child VALUES (99)"));

            assertEquals(1, run(database, "SELECT * FROM child").rows().size());
        }
    }

    @Test void recoveryPreservesNullability() throws Exception {
        Path log = directory.resolve("not-null.log");
        try (Database database = Database.open(log, 1)) {
            run(database, "CREATE TABLE people (id INT NOT NULL, name TEXT)");
            run(database, "INSERT INTO people VALUES (1, NULL)");
        }

        try (Database database = Database.open(log, 1)) {
            rejectUnchanged(database, "INSERT INTO people VALUES (NULL, 'Ada')");
            rejectUnchanged(database, "UPDATE people SET id = NULL");
            run(database, "INSERT INTO people (id) VALUES (2)");

            assertEquals(2,
                    run(database, "SELECT * FROM people WHERE name IS NULL").rows().size());
        }
    }

    @Test void multipleRequiredColumnsAreCaseInsensitive() throws Exception {
        try (Database database = new Database()) {
            run(database, "CREATE TABLE people (ID INT not null, Name TEXT NOT NULL, age INT)");
            run(database, "INSERT INTO people (id, name) VALUES (1, 'Ada')");

            rejectUnchanged(database, "INSERT INTO people VALUES (NULL, 'Lin', 20)");
            rejectUnchanged(database, "INSERT INTO people VALUES (2, NULL, 20)");
            rejectUnchanged(database, "INSERT INTO people (id) VALUES (2)");
            rejectUnchanged(database, "UPDATE people SET name = NULL");

            run(database, "DELETE FROM people");
            assertTrue(run(database, "SELECT * FROM people").rows().isEmpty());
        }
    }
}