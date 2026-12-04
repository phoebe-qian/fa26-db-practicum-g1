package dbms;

import dbms.data.Database;
import dbms.data.Row;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import dbms.storage.PageHeader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Restart, rollback, a torn page, and a checkpoint, through the terminal and the window's open path. */
class PersistentStorageTest {
    private static void run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);
    }

    private static List<Row> rows(Database database) {
        var ast = new JSqlParserAdapter().parse("SELECT * FROM people");
        return new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database).rows();
    }

    private static Row row(Object... values) {
        return new Row(List.of(values));
    }

    /** The terminal and a later open, the same one the window uses, see the committed row in the page file. */
    @Test void terminalAndWindowRestartFromThePageFile(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        String first = runTerminal("""
                CREATE TABLE people (name TEXT);
                INSERT INTO people VALUES ('Ada');
                exit
                """, "--recovery-log", log.toString());
        assertTrue(first.contains("Page file " + Database.pageFile(log)));
        assertTrue(Files.exists(Database.pageFile(log)));
        assertTrue(Files.size(Database.pageFile(log)) > 0);

        String second = runTerminal("SELECT * FROM people\nexit\n", "--recovery-log", log.toString());
        assertTrue(second.contains("Ada"));

        try (Database window = Main.openSession(log, 8)) {
            assertEquals(List.of(row("Ada")), rows(window));
        }
        assertTrue(Files.exists(Database.pageFile(log)));
        assertTrue(Files.exists(log));
    }

    /** The log names pages. The row text is in the page file, and it is still there after a restart. */
    @Test void logStoresPageListsAndRestartReadsThePageFile(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = Database.open(log, 4);
        run(database, "CREATE TABLE people (name TEXT)");
        run(database, "INSERT INTO people VALUES ('zephyr-marker')");
        database.abandon();

        String logged = Files.readString(log, StandardCharsets.ISO_8859_1);
        String pages = Files.readString(Database.pageFile(log), StandardCharsets.ISO_8859_1);
        assertFalse(logged.contains("zephyr-marker"));
        assertTrue(pages.contains("zephyr-marker"));

        try (Database again = Database.open(log, 4)) {
            assertEquals(List.of(row("zephyr-marker")), rows(again));
        }
    }

    /** A transaction still open at the crash is gone. Clear rolls it back and leaves the committed row. */
    @Test void uncommittedWorkIsDroppedAndClearKeepsCommittedRows(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = Database.open(log, 4);
        run(database, "CREATE TABLE people (name TEXT)");
        run(database, "INSERT INTO people VALUES ('Ada')");
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin')");
        database.restore(database.capture());

        assertEquals(List.of(row("Ada")), rows(database));
        database.close();

        try (Database again = Database.open(log, 4)) {
            assertEquals(List.of(row("Ada")), rows(again));
        }
        assertTrue(Files.size(Database.pageFile(log)) > 0);
    }

    /** A second session cannot open the page file while the first still holds it. */
    @Test void secondOpenIsRejected(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database first = Database.open(log, 4);
        try {
            IOException failure = assertThrows(IOException.class, () -> Database.open(log, 4));
            assertTrue(failure.getMessage().contains("already open"));
            assertTrue(failure.getMessage().contains(log.toString()));
        } finally {
            first.abandon();
        }
    }

    /** A checksum failure on a committed page stops recovery. One on a page no committed list names does not. */
    @Test void committedChecksumFailureStopsRecoveryAndAnUnpublishedOneDoesNot(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Path pages = Database.pageFile(log);
        Database database = Database.open(log, 4);
        run(database, "CREATE TABLE people (name TEXT)");
        run(database, "INSERT INTO people VALUES ('Ada')");
        long committedSize = Files.size(pages);
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin')");
        database.abandon();
        assertTrue(Files.size(pages) > committedSize);

        byte[] unpublished = Files.readAllBytes(pages);
        unpublished[unpublished.length - 10] ^= 1;
        Files.write(pages, unpublished);
        try (Database recovered = Database.open(log, 4)) {
            assertEquals(List.of(row("Ada")), rows(recovered));
        }

        byte[] committed = Files.readAllBytes(pages);
        committed[PageHeader.SIZE + 4] ^= 1;
        Files.write(pages, committed);
        assertThrows(IOException.class, () -> Database.open(log, 4));
        assertArrayEquals(committed, Files.readAllBytes(pages));
    }

    /** A checkpoint replaces the old entries. The committed row stays, and the log is smaller. */
    @Test void checkpointShrinksTheLogAndKeepsCommittedRows(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = Database.open(log, 4);
        run(database, "CREATE TABLE people (name TEXT)");
        run(database, "INSERT INTO people VALUES ('Ada')");
        for (int i = 0; i < 8; i++) run(database, "UPDATE people SET name = 'Ada" + i + "'");
        long before = Files.size(log);

        database.checkpoint();

        long after = Files.size(log);
        System.out.println("recovery log bytes before=" + before + " after=" + after);
        assertTrue(after < before, "log bytes before=" + before + " after=" + after);
        database.abandon();

        try (Database again = Database.open(log, 4)) {
            assertEquals(List.of(row("Ada7")), rows(again));
        }
    }

    /** A failed checkpoint leaves the previous log, and a later restart still has the committed row. */
    @Test void failedCheckpointLeavesTheCommittedLog(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = Database.open(log, 4);
        run(database, "CREATE TABLE people (name TEXT)");
        run(database, "INSERT INTO people VALUES ('Ada')");
        byte[] before = Files.readAllBytes(log);
        Files.createDirectory(log.resolveSibling(log.getFileName() + ".checkpoint"));

        assertThrows(IOException.class, database::checkpoint);

        assertArrayEquals(before, Files.readAllBytes(log));
        assertEquals(List.of(row("Ada")), rows(database));
        database.abandon();
        Database again = Database.open(log, 4);
        try {
            assertEquals(List.of(row("Ada")), rows(again));
        } finally {
            again.abandon();
        }
    }

    /** A leftover checkpoint file is not the log. Recovery uses the log that was actually installed. */
    @Test void partialCheckpointFileIsIgnored(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = Database.open(log, 4);
        run(database, "CREATE TABLE people (name TEXT)");
        run(database, "INSERT INTO people VALUES ('Ada')");
        database.abandon();
        Files.writeString(log.resolveSibling(log.getFileName() + ".checkpoint"), "torn checkpoint");

        try (Database again = Database.open(log, 4)) {
            assertEquals(List.of(row("Ada")), rows(again));
        }
    }

    private static String runTerminal(String input, String... args) throws IOException {
        InputStream realIn = System.in;
        PrintStream realOut = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setIn(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
        System.setOut(new PrintStream(out));
        try {
            Main.main(args);
        } finally {
            System.setIn(realIn);
            System.setOut(realOut);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
