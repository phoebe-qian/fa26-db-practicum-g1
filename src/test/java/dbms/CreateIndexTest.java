package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.AstNode;
import dbms.parser.ast.LiteralAst;
import dbms.planner.CostBasedPlanner;
import dbms.planner.SimplePlanner;
import dbms.planner.plan.FilterPlan;
import dbms.planner.plan.IndexScanPlan;
import dbms.planner.plan.InsertPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.ScanPlan;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CreateIndexTest {
    private static AstNode parse(String sql) { return new JSqlParserAdapter().parse(sql); }

    private static Table run(Database database, String sql) {
        return new SimpleEvaluator().evaluate(new CostBasedPlanner().plan(parse(sql), database), database);
    }

    /** The access path under the real weights. An index is chosen when it can serve the predicate. */
    private static Plan access(Database database, String sql) {
        Plan plan = new CostBasedPlanner().plan(parse(sql), database);
        return assertInstanceOf(ProjectPlan.class, plan).input();
    }

    private static Database people() {
        Database database = new Database();
        run(database, "CREATE TABLE people (name TEXT, age INTEGER)");
        run(database, "INSERT INTO people VALUES ('Ada', 30)");
        return database;
    }

    @Test void createIndexIsUsedAndDropIndexScans() throws Exception {
        Database loaded = new Database();
        loaded.addTable("data", new CsvLoader().load(Path.of("data/sample-5-ppl.csv")));
        String query = "SELECT name FROM data WHERE age = 30";
        assertInstanceOf(ScanPlan.class, assertInstanceOf(FilterPlan.class, access(loaded, query)).input());

        Database database = people();
        Table created = run(database, "CREATE INDEX age_idx ON people (age)");
        assertEquals(List.of(new Column("index", ColumnType.TEXT), new Column("column", ColumnType.TEXT)),
                created.schema());
        assertEquals(List.of(new Row(List.of("age_idx", "age"))), created.rows());

        String sql = "SELECT name FROM people WHERE age = 30";
        assertInstanceOf(IndexScanPlan.class, access(database, sql));
        assertEquals(List.of(new Row(List.of("Ada"))), run(database, sql).rows());

        run(database, "INSERT INTO people VALUES ('Lin', 30)");
        assertInstanceOf(IndexScanPlan.class, access(database, sql));
        assertEquals(List.of(new Row(List.of("Ada")), new Row(List.of("Lin"))), run(database, sql).rows());

        run(database, "UPDATE people SET age = 31 WHERE name = 'Lin'");
        assertEquals(List.of(new Row(List.of("Ada"))), run(database, "SELECT name FROM people WHERE age = 30").rows());
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE age = 31"));

        Table dropped = run(database, "DROP INDEX age_idx");
        assertEquals(List.of(new Row(List.of("age_idx", "age"))), dropped.rows());
        assertInstanceOf(ScanPlan.class, assertInstanceOf(FilterPlan.class, access(database, sql)).input());
        assertEquals(List.of(new Row(List.of("Ada"))), run(database, sql).rows());
    }

    @Test void duplicateNameOrColumnIsAnError() {
        Database database = people();
        run(database, "CREATE INDEX age_idx ON people (age)");
        assertThrows(IllegalArgumentException.class, () -> run(database, "CREATE INDEX other ON people (age)"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "CREATE INDEX AGE_IDX ON people (name)"));
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE age = 30"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "CREATE INDEX missing ON people (nope)"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "CREATE INDEX missing ON absent (age)"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "DROP INDEX missing"));
    }

    @Test void unorderedColumnIsRejectedAndALaterWriteKeepsTheOldIndex() {
        Database mixed = new Database();
        mixed.addTable("data", new Table(List.of(new Column("v", ColumnType.TEXT)),
                List.of(new Row(List.of(1L)), new Row(List.of("x")))));
        IllegalArgumentException mixedError = assertThrows(IllegalArgumentException.class,
                () -> run(mixed, "CREATE INDEX v_idx ON data (v)"));
        assertTrue(mixedError.getMessage().contains("v"));
        assertInstanceOf(ScanPlan.class,
                assertInstanceOf(FilterPlan.class, access(mixed, "SELECT v FROM data WHERE v = 'x'")).input());

        Database database = new Database();
        run(database, "CREATE TABLE nums (n DOUBLE)");
        run(database, "INSERT INTO nums VALUES (1)");
        database.addTable("nan", new Table(List.of(new Column("n", ColumnType.DOUBLE)),
                List.of(new Row(List.of(Double.NaN)))));
        IllegalArgumentException nanError = assertThrows(IllegalArgumentException.class,
                () -> run(database, "CREATE INDEX nan_idx ON nan (n)"));
        assertTrue(nanError.getMessage().contains("n"));

        run(database, "CREATE INDEX n_idx ON nums (n)");
        InsertPlan nan = new InsertPlan("nums", List.of(), List.of(List.of(new LiteralAst(Double.NaN))));
        assertThrows(IllegalArgumentException.class, () -> new SimpleEvaluator().evaluate(nan, database));
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT n FROM nums WHERE n = 1"));
        assertEquals(List.of(new Row(List.of(1L))), run(database, "SELECT n FROM nums WHERE n = 1").rows());
    }

    @Test void rejectedFormsDoNotParse() {
        for (String sql : List.of(
                "CREATE INDEX IF NOT EXISTS age_idx ON people (age)",
                "CREATE INDEX age_idx ON people (age, name)",
                "CREATE INDEX age_idx ON people (age ASC)",
                "DROP INDEX IF EXISTS age_idx",
                "DROP TABLE people")) {
            assertThrows(IllegalArgumentException.class, () -> parse(sql), sql);
        }
    }

    @Test void rollbackRestoresIndexDefinitions() {
        Database database = people();
        run(database, "BEGIN");
        run(database, "CREATE INDEX age_idx ON people (age)");
        run(database, "ROLLBACK");
        assertEquals(List.of(), database.log());
        String sql = "SELECT name FROM people WHERE age = 30";
        assertInstanceOf(ScanPlan.class, assertInstanceOf(FilterPlan.class, access(database, sql)).input());

        run(database, "BEGIN");
        run(database, "CREATE INDEX age_idx ON people (age)");
        Table committed = run(database, "COMMIT");
        assertEquals(1, database.log().size());
        assertTrue(database.log().get(0).changes().get(0).startsWith("CreateIndexPlan[name=age_idx"));
        assertTrue(committed.toString().contains("CreateIndexPlan[name=age_idx"));
        assertInstanceOf(IndexScanPlan.class, access(database, sql));

        run(database, "BEGIN");
        run(database, "DROP INDEX age_idx");
        run(database, "ROLLBACK");
        assertEquals(1, database.log().size());
        assertInstanceOf(IndexScanPlan.class, access(database, sql));
    }

    @Test void uniqueIndexRejectsADuplicateAndAllowsNulls() {
        Database database = people();
        run(database, "CREATE UNIQUE INDEX age_idx ON people (age)");
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE age = 30"));
        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class,
                () -> run(database, "INSERT INTO people VALUES ('Lin', 30)"));
        assertTrue(duplicate.getMessage().contains("age"));
        assertEquals(List.of(new Row(List.of("Ada"))), run(database, "SELECT name FROM people WHERE age = 30").rows());
        run(database, "INSERT INTO people VALUES ('Lin', 31)");
        assertThrows(IllegalArgumentException.class, () -> run(database, "UPDATE people SET age = 30 WHERE name = 'Lin'"));
        assertEquals(List.of(new Row(List.of("Lin"))), run(database, "SELECT name FROM people WHERE age = 31").rows());

        run(database, "INSERT INTO people VALUES ('Mae', NULL)");
        run(database, "INSERT INTO people VALUES ('Grace', NULL)");
        assertEquals(List.of(new Row(List.of("Mae")), new Row(List.of("Grace"))),
                run(database, "SELECT name FROM people WHERE age IS NULL").rows());

        Database shared = new Database();
        run(shared, "CREATE TABLE people (name TEXT, age INTEGER)");
        run(shared, "INSERT INTO people VALUES ('Ada', 30)");
        run(shared, "INSERT INTO people VALUES ('Lin', 30)");
        IllegalArgumentException existing = assertThrows(IllegalArgumentException.class,
                () -> run(shared, "CREATE UNIQUE INDEX age_idx ON people (age)"));
        assertTrue(existing.getMessage().contains("age"));
        assertInstanceOf(ScanPlan.class, assertInstanceOf(FilterPlan.class,
                access(shared, "SELECT name FROM people WHERE age = 30")).input());
    }

    @Test void orNotAndNotEqualScan() {
        Database database = people();
        run(database, "CREATE INDEX age_idx ON people (age)");
        run(database, "CREATE INDEX name_idx ON people (name)");
        for (String sql : List.of(
                "SELECT name FROM people WHERE age <> 30",
                "SELECT name FROM people WHERE NOT age > 30",
                "SELECT name FROM people WHERE age = 30 OR name = 'Ada'")) {
            assertInstanceOf(ScanPlan.class, assertInstanceOf(FilterPlan.class, access(database, sql)).input(), sql);
        }
    }
}
