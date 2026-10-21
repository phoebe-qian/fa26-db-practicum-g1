package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TransactionTest {
    private static Table run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);
    }

    private static Database people() {
        Database database = new Database();
        run(database, "CREATE TABLE people (name TEXT, age INTEGER)");
        run(database, "INSERT INTO people VALUES ('Ada', 30)");
        return database;
    }

    private static List<Row> rows(Database database) {
        return run(database, "SELECT * FROM people").rows();
    }

    private static Row row(Object... values) {
        return new Row(List.of(values));
    }

    @Test void commitAppendsRecordAndRollbackLeavesNone() {
        Database database = people();

        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");

        assertEquals(1, database.log().size());
        CommitRecord committed = database.log().get(0);
        assertEquals(1, committed.changes().size());
        assertTrue(committed.changes().get(0).startsWith("InsertPlan[tableName=people"));
        List<Row> afterCommit = List.of(row("Ada", 30L), row("Lin", 20L));
        assertEquals(afterCommit, rows(database));

        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Cy', 40)");
        run(database, "UPDATE people SET age = 31 WHERE name = 'Ada'");
        run(database, "DELETE FROM people WHERE name = 'Lin'");
        run(database, "ROLLBACK");

        assertEquals(List.of(committed), database.log());
        assertEquals(afterCommit, rows(database));
    }

    @Test void rollbackUndoesInsert() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "ROLLBACK");
        assertEquals(List.of(row("Ada", 30L)), rows(database));
    }

    @Test void rollbackUndoesUpdate() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "UPDATE people SET age = 31");
        run(database, "ROLLBACK");
        assertEquals(List.of(row("Ada", 30L)), rows(database));
    }

    @Test void rollbackUndoesDelete() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "DELETE FROM people");
        run(database, "ROLLBACK");
        assertEquals(List.of(row("Ada", 30L)), rows(database));
    }

    @Test void rollbackUndoesCreateTable() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "CREATE TABLE pets (name TEXT)");
        run(database, "ROLLBACK");
        assertFalse(database.hasTable("pets"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "SELECT * FROM pets"));
    }

    @Test void committedWorkSurvivesLaterRollback() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Cy', 40)");
        run(database, "ROLLBACK");
        assertEquals(List.of(row("Ada", 30L), row("Lin", 20L)), rows(database));
        assertEquals(1, database.log().size());
    }

    @Test void severalChangesGoIntoOneRecordInOrder() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "CREATE TABLE pets (name TEXT)");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "UPDATE people SET age = 21 WHERE name = 'Lin'");
        run(database, "DELETE FROM people WHERE name = 'Ada'");
        run(database, "COMMIT");

        assertEquals(1, database.log().size());
        List<String> changes = database.log().get(0).changes();
        assertEquals(4, changes.size());
        assertTrue(changes.get(0).startsWith("CreateTablePlan[tableName=pets"));
        assertTrue(changes.get(1).startsWith("InsertPlan[tableName=people"));
        assertTrue(changes.get(2).startsWith("UpdatePlan[tableName=people"));
        assertTrue(changes.get(3).startsWith("DeletePlan[tableName=people"));
    }

    @Test void twoTransactionsGiveTwoRecordsWithIncreasingIds() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Cy', 40)");
        run(database, "COMMIT");

        List<CommitRecord> log = database.log();
        assertEquals(2, log.size());
        assertTrue(log.get(0).transactionId() < log.get(1).transactionId());
    }

    @Test void selectInsideTransactionSeesUncommittedChanges() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        assertEquals(List.of(row("Ada", 30L), row("Lin", 20L)), rows(database));
    }

    @Test void failedStatementIsNotAddedToRecord() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        assertThrows(IllegalArgumentException.class, () -> run(database, "INSERT INTO people VALUES ('Cy', 'old')"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "UPDATE missing SET age = 1"));
        run(database, "COMMIT");

        List<String> changes = database.log().get(0).changes();
        assertEquals(1, changes.size());
        assertTrue(changes.get(0).startsWith("InsertPlan[tableName=people"));
    }

    @Test void secondBeginErrorsAndFirstTransactionCanStillCommit() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        var error = assertThrows(IllegalArgumentException.class, () -> run(database, "BEGIN"));
        assertTrue(error.getMessage().contains("concurrent transactions are not supported"));

        run(database, "COMMIT");
        assertEquals(1, database.log().size());
        assertEquals(1, database.log().get(0).changes().size());
        assertEquals(List.of(row("Ada", 30L), row("Lin", 20L)), rows(database));
    }

    @Test void commitAndRollbackRequireOpenTransaction() {
        Database database = people();
        assertThrows(IllegalArgumentException.class, () -> run(database, "COMMIT"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "ROLLBACK"));
    }

    @Test void commitAndRollbackCloseTheTransaction() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");
        assertThrows(IllegalArgumentException.class, () -> run(database, "COMMIT"));

        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Cy', 40)");
        run(database, "ROLLBACK");
        assertThrows(IllegalArgumentException.class, () -> run(database, "COMMIT"));
    }

    @Test void changesOutsideTransactionAreNotLogged() {
        Database database = people();
        run(database, "UPDATE people SET age = 31");
        run(database, "DELETE FROM people");
        assertTrue(database.log().isEmpty());

        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");
        run(database, "INSERT INTO people VALUES ('Cy', 40)");
        assertEquals(1, database.log().size());
        assertEquals(1, database.log().get(0).changes().size());
    }

    @Test void otherTransactionFormsStillError() {
        Database database = people();
        for (String sql : List.of("SAVEPOINT s", "BEGIN TRANSACTION", "START TRANSACTION", "COMMIT WORK")) {
            assertThrows(IllegalArgumentException.class, () -> run(database, sql), sql);
        }
    }
}
