package dbms;

import dbms.data.Database;
import dbms.data.Table;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ConstraintTest {
    @TempDir Path directory;

    private static Table run(Database database, String sql) {
        return new SimpleEvaluator().evaluate(
                new SimplePlanner().plan(new JSqlParserAdapter().parse(sql), database), database);
    }

    private static void rejectUnchanged(Database database, String sql) {
        var before = database.capture();
        assertThrows(IllegalArgumentException.class, () -> run(database, sql), sql);
        assertEquals(before, database.capture(), sql);
    }

    @Test void writesEnforceKeysAtomicallyInMemoryAndOnPages() throws Exception {
        try (Database memory = new Database(); Database pages = Database.temporary(1)) {
            for (Database database : new Database[] {memory, pages}) {
                run(database, "CREATE TABLE parents (id INT PRIMARY KEY, label TEXT)");
                run(database, "CREATE TABLE child (id INT PRIMARY KEY, pid INT REFERENCES PARENTS(ID))");
                run(database, "INSERT INTO parents VALUES (1, 'one'), (2, 'two')");
                run(database, "INSERT INTO child VALUES (10, 1), (11, NULL)");
                rejectUnchanged(database, "INSERT INTO parents VALUES (3, 'three'), (1, 'duplicate')");
                rejectUnchanged(database, "INSERT INTO parents VALUES (NULL, 'null')");
                rejectUnchanged(database, "INSERT INTO parents (label) VALUES ('omitted')");
                rejectUnchanged(database, "UPDATE parents SET id = 1");
                rejectUnchanged(database, "UPDATE parents SET id = NULL WHERE id = 2");
                rejectUnchanged(database, "INSERT INTO child VALUES (12, 2), (13, 99)");
                rejectUnchanged(database, "UPDATE child SET pid = 99");
                rejectUnchanged(database, "UPDATE parents SET id = 3 WHERE id = 1");
                rejectUnchanged(database, "DELETE FROM parents");
                run(database, "UPDATE parents SET id = 3 WHERE id = 2");
                run(database, "UPDATE child SET pid = 3 WHERE id = 10");
                run(database, "DELETE FROM parents WHERE id = 1");
                assertEquals(1, run(database, "SELECT * FROM parents WHERE id = 3").rows().size());
                run(database, "UPDATE child SET pid = NULL");
                run(database, "DELETE FROM parents");
                assertTrue(run(database, "SELECT * FROM parents").rows().isEmpty());
                assertEquals(2, run(database, "SELECT * FROM child WHERE pid IS NULL").rows().size());
            }
        }
    }

    @Test void compositeNamedKeysUseNumericEqualityAndAllowPartialNullReferences() {
        Database database = new Database();
        run(database, "CREATE TABLE parents (a DOUBLE, b TEXT, CONSTRAINT pk PRIMARY KEY (a, b))");
        run(database, "CREATE TABLE child (a DOUBLE, b TEXT, CONSTRAINT fk FOREIGN KEY (a, b) REFERENCES parents(a, b))");
        run(database, "INSERT INTO parents VALUES (1, 'x'), (1, 'y')");
        run(database, "INSERT INTO child VALUES (1.0, 'x'), (99, NULL), (NULL, 'missing')");
        rejectUnchanged(database, "INSERT INTO parents VALUES (1.0, 'x')");
        rejectUnchanged(database, "INSERT INTO parents VALUES (2, NULL)");
        rejectUnchanged(database, "INSERT INTO child VALUES (2, 'x')");
        rejectUnchanged(database, "DELETE FROM parents WHERE b = 'x'");
        run(database, "DELETE FROM parents WHERE b = 'y'");
        assertEquals(1, run(database, "SELECT * FROM parents").rows().size());
    }

    @Test void selfReferencesValidateTheFinalStatementState() {
        Database database = new Database();
        run(database, "CREATE TABLE nodes (id INT PRIMARY KEY, parent INT, FOREIGN KEY (parent) REFERENCES nodes(id))");
        run(database, "INSERT INTO nodes VALUES (1, 2), (2, 1)");
        rejectUnchanged(database, "DELETE FROM nodes WHERE id = 1");
        rejectUnchanged(database, "UPDATE nodes SET id = 3, parent = 3 WHERE id = 1");
        run(database, "DELETE FROM nodes");
        assertTrue(run(database, "SELECT * FROM nodes").rows().isEmpty());
    }

    @Test void rollbackRestoresRowsAndRemovesNewConstraintDefinitions() throws Exception {
        try (Database database = Database.temporary(1)) {
            run(database, "CREATE TABLE parents (id INT PRIMARY KEY)");
            run(database, "CREATE TABLE child (pid INT, FOREIGN KEY (pid) REFERENCES parents(id))");
            run(database, "INSERT INTO parents VALUES (1)");
            run(database, "INSERT INTO child VALUES (1)");
            var before = database.capture();
            run(database, "BEGIN");
            rejectUnchanged(database, "DELETE FROM parents");
            run(database, "DELETE FROM child");
            run(database, "UPDATE parents SET id = 2");
            run(database, "CREATE TABLE transient_child (pid INT REFERENCES parents(id))");
            run(database, "INSERT INTO transient_child VALUES (2)");
            run(database, "ROLLBACK");
            assertEquals(before, database.capture());
            assertTrue(database.log().isEmpty());
            rejectUnchanged(database, "DELETE FROM parents");
            rejectUnchanged(database, "INSERT INTO parents VALUES (1)");
            run(database, "CREATE TABLE transient_child (pid INT)");
            run(database, "INSERT INTO transient_child VALUES (999), (999), (NULL)");
            run(database, "BEGIN");
            run(database, "CREATE TABLE transient_parent (id INT PRIMARY KEY)");
            run(database, "ROLLBACK");
            run(database, "CREATE TABLE transient_parent (id INT)");
            run(database, "INSERT INTO transient_parent VALUES (NULL), (1), (1)");
        }
    }

    @Test void invalidDefinitionsAndUnsupportedActionsLeaveCatalogUnchanged() {
        Database database = new Database();
        run(database, "CREATE TABLE parents (id INT PRIMARY KEY, other INT)");
        for (String definition : new String[] {
                "id INT PRIMARY KEY, other INT PRIMARY KEY",
                "id INT, PRIMARY KEY (missing)",
                "id INT, PRIMARY KEY (id, id)",
                "id INT, FOREIGN KEY (id) REFERENCES absent(id)",
                "id INT, FOREIGN KEY (id) REFERENCES parents(other)",
                "id TEXT REFERENCES parents(id)",
                "id INT, FOREIGN KEY (missing) REFERENCES parents(id)",
                "id INT, other INT, FOREIGN KEY (id, other) REFERENCES parents(id)",
                "id INT, FOREIGN KEY (id) REFERENCES parents(id) ON DELETE NO ACTION",
                "id INT, FOREIGN KEY (id) REFERENCES parents(id) ON DELETE CASCADE",
                "id INT, FOREIGN KEY (id) REFERENCES parents(id) ON UPDATE SET NULL",
                "id INT UNIQUE", "id INT CHECK (id > 0)"}) {
            rejectUnchanged(database, "CREATE TABLE invalid (" + definition + ")");
        }
    }

    @Test void recoveryKeepsConstraintsAndDiscardsRolledBackDefinitions() throws Exception {
        Path log = directory.resolve("constraints.log");
        try (Database database = Database.temporary(1)) {
            database.recover(log);
            run(database, "BEGIN");
            run(database, "CREATE TABLE parents (id INT PRIMARY KEY)");
            run(database, "INSERT INTO parents VALUES (1)");
            run(database, "CREATE TABLE child (pid INT REFERENCES parents(id))");
            run(database, "INSERT INTO child VALUES (1)");
            run(database, "COMMIT");
            run(database, "CREATE TABLE extra (id INT PRIMARY KEY, pid INT REFERENCES parents(id))");
            run(database, "INSERT INTO extra VALUES (2, 1)");
            rejectUnchanged(database, "DELETE FROM parents");
            run(database, "BEGIN");
            run(database, "CREATE TABLE gone (id INT PRIMARY KEY)");
            run(database, "DELETE FROM child");
            run(database, "ROLLBACK");
        }
        try (Database database = Database.temporary(1)) {
            database.recover(log);
            assertFalse(database.hasTable("gone"));
            rejectUnchanged(database, "INSERT INTO extra VALUES (2, 1)");
            rejectUnchanged(database, "INSERT INTO extra VALUES (3, 99)");
            assertEquals(1, run(database, "SELECT * FROM child").rows().size());
            rejectUnchanged(database, "DELETE FROM parents");
            rejectUnchanged(database, "UPDATE parents SET id = 2");
            rejectUnchanged(database, "INSERT INTO parents VALUES (1)");
            rejectUnchanged(database, "INSERT INTO parents VALUES (NULL)");
            rejectUnchanged(database, "INSERT INTO child VALUES (99)");
        }
    }
}
