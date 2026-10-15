package dbms;

import dbms.data.CsvLoader;
import dbms.data.Database;
import dbms.data.Row;
import dbms.data.Table;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CsvIntegrationTest {
    @Test void loadsCsvAndFiltersRows(@TempDir Path tempDir) throws IOException {
        // This validates the end-to-end flow for a real CSV file: load -> register table -> parse -> plan -> evaluate.
        // It proves that a CSV-backed table can be filtered with a numeric comparison and still return the expected rows.
        Path csv = tempDir.resolve("people.csv");
        Files.writeString(csv, "name,age,city,score\nAda,30,NYC,95\nLin,20,Boston,88\nBob,25,Chicago,91\nGrace,25,Seattle,92\n");

        Database database = new Database();
        database.addTable("data", new CsvLoader().load(csv));

        var ast = new JSqlParserAdapter().parse("SELECT * FROM data WHERE score > 90");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);

        assertEquals(List.of(
                new Row(List.of("Ada", 30L, "NYC", 95L)),
                new Row(List.of("Bob", 25L, "Chicago", 91L)),
                new Row(List.of("Grace", 25L, "Seattle", 92L))), result.rows());
    }

    @Test void projectsSpecificColumnsFromCsvRows(@TempDir Path tempDir) throws IOException {
        // This verifies that a CSV-loaded table supports projection of a subset of columns while still applying a filter.
        // It confirms the planner/evaluator path works for SELECT name, city FROM ... WHERE score >= 91.
        Path csv = tempDir.resolve("people.csv");
        Files.writeString(csv, "name,age,city,score\nAda,30,NYC,95\nLin,20,Boston,88\nBob,25,Chicago,91\nGrace,25,Seattle,92\n");

        Database database = new Database();
        database.addTable("data", new CsvLoader().load(csv));

        var ast = new JSqlParserAdapter().parse("SELECT name, city FROM data WHERE score >= 91");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);

        assertEquals(List.of(
                new Row(List.of("Ada", "NYC")),
                new Row(List.of("Bob", "Chicago")),
                new Row(List.of("Grace", "Seattle"))), result.rows());
    }

    @Test void filtersByEqualityAndMultipleSelectedColumns(@TempDir Path tempDir) throws IOException {
        // This covers a string-equality predicate and a projection that selects multiple columns.
        // It ensures the system handles column names, string comparisons, and the real loaded CSV schema together.
        Path csv = tempDir.resolve("people.csv");
        Files.writeString(csv, "name,age,city,score\nAda,30,NYC,95\nLin,20,Boston,88\nBob,25,Chicago,91\nGrace,25,Seattle,92\n");

        Database database = new Database();
        database.addTable("data", new CsvLoader().load(csv));

        var ast = new JSqlParserAdapter().parse("SELECT name, age, city FROM data WHERE city = 'Chicago'");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);

        assertEquals(List.of(
                new Row(List.of("Bob", 25L, "Chicago"))), result.rows());
    }


    @Test
    void createdTableCoexistsWithCsvTable(@TempDir Path tempDir) throws IOException {

        Path csv = tempDir.resolve("people.csv");
        Files.writeString(csv, "name,age\nAda,30\n");

        Database database = new Database();
        database.addTable("data", new CsvLoader().load(csv));

        var evaluator = new SimpleEvaluator();
        var planner = new SimplePlanner();
        var parser = new JSqlParserAdapter();

        evaluator.evaluate(
                planner.plan(parser.parse(
                        "CREATE TABLE scores (name TEXT, score DOUBLE)")),
                database);

        assertEquals(List.of(new Row(List.of("Ada", 30L))),
                evaluator.evaluate(
                        planner.plan(parser.parse("SELECT * FROM data")),
                        database).rows());

        Table scores = evaluator.evaluate(
                planner.plan(parser.parse("SELECT * FROM scores")),
                database);

        assertEquals(List.of("name", "score"),
                scores.schema().stream().map(c -> c.name()).toList());

        assertTrue(scores.rows().isEmpty());
    }

    @Test
    void insertsUpdatesAndDeletesRowsVisibleToSelect(@TempDir Path tempDir)
            throws IOException {

        Path csv = tempDir.resolve("people.csv");
        Files.writeString(csv,
                "name,age,city\n" +
                "Ada,30,NYC\n" +
                "Lin,20,Boston\n" +
                "Bob,25,Chicago\n" +
                "Grace,25,Seattle\n");

        Database database = new Database();
        database.addTable("data", new CsvLoader().load(csv));

        JSqlParserAdapter parser = new JSqlParserAdapter();
        SimplePlanner planner = new SimplePlanner();
        SimpleEvaluator evaluator = new SimpleEvaluator();

        // INSERT
        evaluator.evaluate(planner.plan(parser.parse(
                "INSERT INTO data (name, age, city) " +
                "VALUES ('Mira', 28, 'Portland'), " +
                "('Noah', 31, 'Portland')")), database);

        Table inserted = evaluator.evaluate(planner.plan(parser.parse(
                "SELECT * FROM data WHERE city = 'Portland'")), database);

        assertEquals(List.of(
                new Row(List.of("Mira", 28L, "Portland")),
                new Row(List.of("Noah", 31L, "Portland"))
        ), inserted.rows());

        // UPDATE
        evaluator.evaluate(planner.plan(parser.parse(
                "UPDATE data SET age = 26, city = 'Seattle' " +
                "WHERE age = 25")), database);

        Table updated = evaluator.evaluate(planner.plan(parser.parse(
                "SELECT * FROM data WHERE age = 26")), database);

        assertEquals(List.of(
                new Row(List.of("Bob", 26L, "Seattle")),
                new Row(List.of("Grace", 26L, "Seattle"))
        ), updated.rows());

        // DELETE
        evaluator.evaluate(planner.plan(parser.parse(
                "DELETE FROM data WHERE age < 25")), database);

        Table remaining = evaluator.evaluate(planner.plan(parser.parse(
                "SELECT * FROM data")), database);

        assertEquals(List.of(
                new Row(List.of("Ada", 30L, "NYC")),
                new Row(List.of("Bob", 26L, "Seattle")),
                new Row(List.of("Grace", 26L, "Seattle")),
                new Row(List.of("Mira", 28L, "Portland")),
                new Row(List.of("Noah", 31L, "Portland"))
        ), remaining.rows());

        assertThrows(IllegalArgumentException.class,
                () -> parser.parse("INSERT INTO data SELECT * FROM data"));
    }
}

