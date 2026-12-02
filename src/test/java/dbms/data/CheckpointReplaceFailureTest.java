package dbms.data;

import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The replacement of the live log is the step a crash can interrupt. The previous log must still recover. */
class CheckpointReplaceFailureTest {
    @Test void crashBeforeLogReplaceKeepsAcknowledgedCommits(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = Database.open(log, 4);
        run(database, "CREATE TABLE people (name TEXT)");
        run(database, "INSERT INTO people VALUES ('Ada')");
        byte[] before = Files.readAllBytes(log);
        RecoveryManager.failBeforeReplace = true;
        try {
            assertThrows(IOException.class, database::checkpoint);
            assertEquals(before.length, Files.size(log));
            assertEquals(List.of(new Row(List.of("Ada"))), rows(database));
        } finally {
            RecoveryManager.failBeforeReplace = false;
            database.abandon();
        }

        try (Database again = Database.open(log, 4)) {
            assertEquals(List.of(new Row(List.of("Ada"))), rows(again));
        }
    }

    private static void run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);
    }

    private static List<Row> rows(Database database) {
        var ast = new JSqlParserAdapter().parse("SELECT name FROM people");
        return new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database).rows();
    }
}
