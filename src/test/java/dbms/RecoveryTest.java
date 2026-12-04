package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A crash here means dropping a database without closing anything, then recovering a new one from the same file. */
class RecoveryTest {
    /** Runs one statement through the parser, planner, and evaluator. */
    private static Table run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);
    }

    /** A new database rebuilt from the log and its page file, as after a restart. */
    private static Database recovered(Path log) throws IOException {
        return Database.open(log, 8);
    }

    /** Drops {@code previous} the way a crash does, then opens the log again. */
    private static Database reopen(Database previous, Path log) throws IOException {
        previous.abandon();
        return recovered(log);
    }

    /** A durable database whose log already holds table people with the row Ada. */
    private static Database people(Path log) throws IOException {
        Database database = recovered(log);
        run(database, "CREATE TABLE people (name TEXT, age INTEGER)");
        run(database, "INSERT INTO people VALUES ('Ada', 30)");
        return database;
    }

    /** Every row of table people. */
    private static List<Row> rows(Database database) {
        return run(database, "SELECT * FROM people").rows();
    }

    /** A row of these values. */
    private static Row row(Object... values) {
        return new Row(List.of(values));
    }

    /** A committed transaction comes back with its rows and its committed record. */
    @Test void committedTransactionSurvivesCrash(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "UPDATE people SET age = 31 WHERE name = 'Ada'");
        run(database, "COMMIT");

        List<CommitRecord> records = database.log();
        Database after = reopen(database, log);

        assertEquals(List.of(row("Ada", 31L), row("Lin", 20L)), rows(after));
        assertEquals(records, after.log());
        assertEquals(1, after.log().size());
    }

    /** ROLLBACK leaves no committed record and none of its rows after a crash. */
    @Test void rolledBackTransactionLeavesNoRecordAfterCrash(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "BEGIN");
        run(database, "DELETE FROM people");
        run(database, "CREATE TABLE pets (name TEXT)");
        run(database, "ROLLBACK");

        Database after = reopen(database, log);

        assertEquals(List.of(row("Ada", 30L)), rows(after));
        assertTrue(after.log().isEmpty());
        assertFalse(after.hasTable("pets"));
    }

    /** A transaction still open at the crash disappears, while earlier commits stay. */
    @Test void openTransactionIsLostInCrash(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Cy', 40)");

        Database after = reopen(database, log);

        assertEquals(List.of(row("Ada", 30L), row("Lin", 20L)), rows(after));
        assertEquals(1, after.log().size());
        run(after, "INSERT INTO people VALUES ('Bo', 50)");
    }

    /** A change outside a transaction is durable but still adds no committed record. */
    @Test void changeOutsideTransactionSurvivesWithoutCommittedRecord(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "UPDATE people SET age = 31");

        Database after = reopen(database, log);

        assertEquals(List.of(row("Ada", 31L)), rows(after));
        assertTrue(after.log().isEmpty());
    }

    /** Transaction ids keep increasing across a restart, and work after it survives the next crash. */
    @Test void recoveredDatabaseKeepsLoggingAndIdsKeepIncreasing(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");

        Database second = reopen(database, log);
        run(second, "BEGIN");
        run(second, "DELETE FROM people WHERE name = 'Ada'");
        run(second, "COMMIT");

        Database third = reopen(second, log);
        assertEquals(List.of(row("Lin", 20L)), rows(third));
        assertEquals(2, third.log().size());
        assertTrue(third.log().get(0).transactionId() < third.log().get(1).transactionId());
    }

    /** Index definitions come back with working trees, including uniqueness, and a dropped index stays dropped. */
    @Test void indexesSurviveCrash(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "CREATE UNIQUE INDEX by_name ON people (name)");
        run(database, "CREATE INDEX by_age ON people (age)");
        run(database, "DROP INDEX by_age");

        Database after = reopen(database, log);

        assertEquals("by_name", after.indexName("people", "name").orElseThrow());
        assertTrue(after.index("people", "name").isPresent());
        assertTrue(after.indexName("people", "age").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> run(after, "INSERT INTO people VALUES ('Ada', 99)"));
    }

    /** An index change inside a committed transaction is recovered with the transaction. */
    @Test void indexChangeInCommittedTransactionSurvives(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "BEGIN");
        run(database, "CREATE INDEX by_age ON people (age)");
        run(database, "COMMIT");

        assertTrue(reopen(database, log).index("people", "age").isPresent());
    }

    /** Every kind of row value comes back with its type, including a NULL and text over the writeUTF limit. */
    @Test void everyValueTypeRoundTrips(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Table table = new Table(
                List.of(new Column("a", ColumnType.INTEGER), new Column("b", ColumnType.DOUBLE),
                        new Column("c", ColumnType.TEXT), new Column("d", ColumnType.TEXT), new Column("e", ColumnType.TEXT)),
                List.of(new Row(List.of(7L, 1.5, "é".repeat(40_000), NullValue.INSTANCE, "true"))));
        Database database = recovered(log);
        database.addTable("values_table", table);

        assertEquals(table, reopen(database, log).table("values_table"));
    }

    /** A table loaded by IMPORT survives without its CSV. */
    @Test void importedCsvSurvivesWithoutTheFile(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Path csv = dir.resolve("people.csv");
        Files.writeString(csv, "name,age\nAda,30\n");
        Database database = recovered(log);
        new CsvTables().importTable(database, "people", csv, false);
        Files.delete(csv);

        assertEquals(List.of(row("Ada", 30L)), rows(reopen(database, log)));
    }

    /** A commit torn by a crash is dropped, and later commits written over it are recovered. */
    @Test void tornLastEntryIsIgnoredAndOverwritten(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");
        byte[] bytes = Files.readAllBytes(log);
        Files.write(log, Arrays.copyOf(bytes, bytes.length - 3));

        Database after = reopen(database, log);
        assertEquals(List.of(row("Ada", 30L)), rows(after));
        assertTrue(after.log().isEmpty());

        run(after, "INSERT INTO people VALUES ('Cy', 40)");
        assertEquals(List.of(row("Ada", 30L), row("Cy", 40L)), rows(reopen(after, log)));
    }

    /** Damage in the middle of the log is an error, because recovering past it would lose committed work. */
    @Test void damageBeforeTheLastEntryIsAnError(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        byte[] bytes = Files.readAllBytes(log);
        bytes[8 + 12 + 4] ^= 1;
        database.abandon();
        Files.write(log, bytes);

        assertThrows(IOException.class, () -> recovered(log));
        assertArrayEquals(bytes, Files.readAllBytes(log));
    }

    /** A path that holds some other file is refused and left unchanged. */
    @Test void fileThatIsNotALogIsRefusedAndKept(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("people.csv");
        Files.writeString(file, "name,age\nAda,30\n");

        assertThrows(IOException.class, () -> recovered(file));
        assertEquals("name,age\nAda,30\n", Files.readString(file));
    }

    /** A COMMIT that cannot reach the log fails and leaves the transaction open with no committed record. */
    @Test void failedLogWriteLeavesTransactionOpen(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        breakLog(log);

        assertThrows(UncheckedIOException.class, () -> run(database, "COMMIT"));

        assertTrue(database.log().isEmpty());
        run(database, "ROLLBACK");
        assertEquals(List.of(row("Ada", 30L)), rows(database));
    }

    /** A change outside a transaction that cannot reach the log does not take effect. */
    @Test void failedLogWriteOutsideTransactionKeepsOldRows(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        breakLog(log);

        assertThrows(UncheckedIOException.class, () -> run(database, "DELETE FROM people"));

        assertEquals(List.of(row("Ada", 30L)), rows(database));
    }

    /** A database that was not opened from a recovery log writes no log and keeps its in-memory behavior. */
    @Test void databaseWithoutRecoveryStaysInMemory(@TempDir Path dir) throws IOException {
        Database database = new Database();
        run(database, "CREATE TABLE people (name TEXT)");
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Ada')");
        run(database, "COMMIT");

        assertEquals(1, database.log().size());
        try (var files = Files.list(dir)) {
            assertEquals(0, files.count());
        }
    }

    /** A table created in a committed transaction was not in the BEGIN snapshot, and comes back with its index. */
    @Test void tableCreatedInCommittedTransactionSurvives(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = recovered(log);
        run(database, "BEGIN");
        run(database, "CREATE TABLE pets (name TEXT)");
        run(database, "INSERT INTO pets VALUES ('Rex')");
        run(database, "CREATE INDEX by_pet ON pets (name)");
        run(database, "COMMIT");

        Database after = reopen(database, log);

        assertEquals(List.of(row("Rex")), run(after, "SELECT * FROM pets").rows());
        assertTrue(after.index("pets", "name").isPresent());
    }

    /** A COMMIT with no changes still leaves its committed record. */
    @Test void emptyCommitKeepsItsRecord(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = recovered(log);
        run(database, "BEGIN");
        run(database, "COMMIT");

        List<CommitRecord> records = database.log();
        assertEquals(records, reopen(database, log).log());
        assertEquals(1, records.size());
    }

    /** Reading the recovered tree finds rows written after its index was created, not just the rows it started with. */
    @Test void recoveredIndexCoversRowsAddedAfterIt(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "CREATE INDEX by_name ON people (name)");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");

        try (Database after = reopen(database, log)) {
            ColumnIndex tree = after.index("people", "name").orElseThrow();
            List<RowAddress> found = tree.range("Lin", true, "Lin", true);
            assertEquals(1, found.size());
            assertEquals("Lin", after.row("people", found.get(0)).valueAt(0));
        }
    }

    /** An index written with other letter cases than its table and its name is still found after recovery. */
    @Test void indexNamesAreCaseInsensitiveAfterRecovery(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "CREATE INDEX By_Name ON PEOPLE (name)");

        Database after = reopen(database, log);

        assertTrue(after.index("people", "name").isPresent());
        run(after, "DROP INDEX BY_NAME");
        assertTrue(after.indexName("people", "name").isEmpty());
    }

    /** CREATE TABLE, CREATE INDEX, and DROP INDEX do not take effect when they cannot reach the log. */
    @Test void failedLogWriteLeavesTablesAndIndexesAlone(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "CREATE INDEX by_name ON people (name)");
        breakLog(log);

        assertThrows(UncheckedIOException.class, () -> run(database, "CREATE TABLE pets (name TEXT)"));
        assertThrows(UncheckedIOException.class, () -> run(database, "CREATE INDEX by_age ON people (age)"));
        assertThrows(UncheckedIOException.class, () -> run(database, "DROP INDEX by_name"));

        assertFalse(database.hasTable("pets"));
        assertTrue(database.indexName("people", "age").isEmpty());
        assertTrue(database.index("people", "name").isPresent());
    }

    /** Retrying a failed COMMIT overwrites what the failed write left behind and commits exactly once. */
    @Test void retriedCommitReplacesPartialWrite(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        byte[] good = Files.readAllBytes(log);
        breakLog(log);
        assertThrows(UncheckedIOException.class, () -> run(database, "COMMIT"));
        Files.delete(log);
        byte[] leftover = Arrays.copyOf(good, good.length + 4096);
        Arrays.fill(leftover, good.length, leftover.length, (byte) 0xFF);
        Files.write(log, leftover);

        run(database, "COMMIT");

        Database after = reopen(database, log);
        assertEquals(List.of(row("Ada", 30L), row("Lin", 20L)), rows(after));
        assertEquals(1, after.log().size());
    }

    /** A last entry cut inside its frame, or complete with a bad checksum, counts as torn and not as damage. */
    @Test void otherTornLastEntriesAreIgnored(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        int committedBytes = (int) Files.size(log);
        run(database, "BEGIN");
        run(database, "INSERT INTO people VALUES ('Lin', 20)");
        run(database, "COMMIT");
        byte[] whole = Files.readAllBytes(log);
        byte[] badChecksum = whole.clone();
        badChecksum[badChecksum.length - 1] ^= 1;
        database.abandon();

        for (byte[] torn : List.of(Arrays.copyOf(whole, committedBytes + 5), badChecksum)) {
            Files.write(log, torn);
            try (Database after = recovered(log)) {
                assertEquals(List.of(row("Ada", 30L)), rows(after));
                assertTrue(after.log().isEmpty());
            }
        }
    }

    /** An impossible entry size is reported as a damaged log and leaves the file unchanged. */
    @Test void negativeEntrySizeIsAnError(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        byte[] bytes = Files.readAllBytes(log);
        Arrays.fill(bytes, 8, 12, (byte) 0xFF);
        database.abandon();
        Files.write(log, bytes);

        assertThrows(IOException.class, () -> recovered(log));
        assertArrayEquals(bytes, Files.readAllBytes(log));
    }

    /** A zero-length file, left by a crash during creation, starts a new log rather than being refused. */
    @Test void zeroLengthFileBecomesANewLog(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Files.createFile(log);

        Database database = people(log);
        assertEquals(List.of(row("Ada", 30L)), rows(database));
        assertEquals(List.of(row("Ada", 30L)), rows(reopen(database, log)));
    }

    /** A path that cannot hold a log fails at startup, not at the first COMMIT. */
    @Test void unusableLogPathFailsAtStartup(@TempDir Path dir) {
        assertThrows(IOException.class, () -> recovered(dir.resolve("missing").resolve("db.log")));
    }

    /** A value the pages cannot store fails the change, and a restart does not show the table. */
    @Test void unknownValueTypeIsRejectedAndNotInstalled(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = recovered(log);
        Table table = new Table(List.of(new Column("a", ColumnType.INTEGER)), List.of(new Row(List.of('x'))));

        assertThrows(IllegalArgumentException.class, () -> database.addTable("numbers", table));

        assertFalse(database.hasTable("numbers"));
        assertFalse(reopen(database, log).hasTable("numbers"));
    }

    /** A statement that fails while rebuilding an index writes nothing to the log. */
    @Test void rejectedStatementsDoNotReachTheLog(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        run(database, "INSERT INTO people VALUES ('Lin', 30)");
        run(database, "CREATE UNIQUE INDEX by_name ON people (name)");
        byte[] before = Files.readAllBytes(log);

        assertThrows(IllegalArgumentException.class, () -> run(database, "INSERT INTO people VALUES ('Ada', 1)"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "CREATE UNIQUE INDEX by_age ON people (age)"));

        assertArrayEquals(before, Files.readAllBytes(log));
    }

    /** The terminal logs its startup CSV, and on restart keeps the recovered table over the CSV. */
    @Test void terminalKeepsRecoveredDataOverCsv(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Path csv = dir.resolve("people.csv");
        Files.writeString(csv, "name,age\nAda,30\n");
        String[] args = {"--csv", csv.toString(), "--recovery-log", log.toString()};

        runTerminal("INSERT INTO data VALUES ('Lin', 20)\nexit\n", args);
        Files.writeString(csv, "name,age\nNew,1\n");
        runTerminal("exit\n", args);

        try (Database database = recovered(log)) {
            assertEquals(List.of(row("Ada", 30L), row("Lin", 20L)), database.table("data").rows());
        }
    }

    /** A damaged log is printed as Error and the terminal returns, leaving the file unchanged. */
    @Test void damagedLogPrintsErrorAndReturns(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);
        byte[] bytes = Files.readAllBytes(log);
        database.abandon();
        Arrays.fill(bytes, 8, 12, (byte) 0xFF);
        Files.write(log, bytes);

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream realErr = System.err;
        System.setErr(new PrintStream(err));
        try {
            runTerminal("SELECT * FROM data\n", "--recovery-log", log.toString());
        } finally {
            System.setErr(realErr);
        }

        String message = err.toString(StandardCharsets.UTF_8);
        assertTrue(message.startsWith("Error: "));
        assertTrue(message.contains(log + " is damaged at byte 8"));
        assertArrayEquals(bytes, Files.readAllBytes(log));
    }

    /** The window takes a recovery log. A missing path is a usage error, before any log is created. */
    @Test void windowAcceptsRecoveryLogAndMissingPathIsRejected(@TempDir Path dir) {
        Path log = dir.resolve("db.log");
        Main.Launch launch = Main.launch(new String[] {"--gui", "--recovery-log", log.toString()});

        assertTrue(launch.gui());
        assertEquals(log, launch.recoveryLog());
        assertThrows(IllegalArgumentException.class, () -> Main.main(new String[] {"--recovery-log"}));
        assertFalse(Files.exists(log));
        assertFalse(Files.exists(Database.pageFile(log)));
    }

    /** A partial final frame header is ignored, and the next durable change replaces that tail. */
    @Test void partialFrameHeaderIsIgnoredAndOverwritten(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("db.log");
        Database database = people(log);

        int goodLength = (int) Files.size(log);

        run(database, "INSERT INTO people VALUES ('Lin', 20)");

        byte[] bytes = Files.readAllBytes(log);
        Files.write(log, Arrays.copyOf(bytes, goodLength + 5));

        Database after = reopen(database, log);
        assertEquals(List.of(row("Ada", 30L)), rows(after));

        after.addTable("pets", new Table(
                List.of(new Column("name", ColumnType.TEXT)),
                List.of(row("Rex"))
        ));

        Database reopened = reopen(after, log);

        assertEquals(List.of(row("Ada", 30L)), rows(reopened));
        assertEquals(List.of(row("Rex")), reopened.table("pets").rows());
    }

    /** Runs the terminal program in this JVM with this typed input, discarding what it prints. */
    private static void runTerminal(String input, String... args) throws IOException {
        InputStream realIn = System.in;
        PrintStream realOut = System.out;
        System.setIn(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
        System.setOut(new PrintStream(new ByteArrayOutputStream()));
        try {
            Main.main(args);
        } finally {
            System.setIn(realIn);
            System.setOut(realOut);
        }
    }

    /** Replaces the log with a directory, so every later write to it fails. */
    private static void breakLog(Path log) throws IOException {
        Files.delete(log);
        Files.createDirectory(log);
    }
}
