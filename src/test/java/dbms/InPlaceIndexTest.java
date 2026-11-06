package dbms;

import dbms.data.CsvTables;
import dbms.data.Column;
import dbms.data.ColumnType;
import dbms.data.Database;
import dbms.data.Row;
import dbms.data.Table;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.AstNode;
import dbms.parser.ast.LiteralAst;
import dbms.planner.CostBasedPlanner;
import dbms.planner.plan.InsertPlan;
import dbms.planner.plan.IndexScanPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ProjectPlan;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InPlaceIndexTest {
    private static AstNode parse(String sql) { return new JSqlParserAdapter().parse(sql); }

    private static Table run(Database database, String sql) {
        return new SimpleEvaluator().evaluate(new CostBasedPlanner().plan(parse(sql), database), database);
    }

    private static Plan access(Database database, String sql) {
        Plan plan = new CostBasedPlanner().plan(parse(sql), database);
        return assertInstanceOf(ProjectPlan.class, plan).input();
    }

    @Test void deleteLeavesTheSlotAndTheIndexFindsALaterRow() throws Exception {
        Database database = people();
        run(database, "CREATE INDEX id_idx ON people (id)");
        run(database, "DELETE FROM people WHERE id = 2");

        Table stored = database.table("people");
        assertEquals(3, stored.slotCount());
        assertFalse(stored.present(1));
        assertEquals(List.of(new Row(List.of(1L, "Ada")), new Row(List.of(3L, "Bea"))),
                run(database, "SELECT * FROM people").rows());
        assertEquals(List.of(new Row(List.of(2L))), run(database, "SELECT COUNT(*) FROM people").rows());
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE id = 3"));
        assertEquals(List.of(new Row(List.of("Bea"))), run(database, "SELECT name FROM people WHERE id = 3").rows());
        assertTrue(run(database, "SELECT name FROM people WHERE id = 2").rows().isEmpty());
        assertTrue(run(database, "EXPLAIN SELECT * FROM people").toString().contains("est cost 2"));

        Path csv = Files.createTempFile("people", ".csv");
        new CsvTables().exportTable(database, "people", csv);
        String exported = Files.readString(csv);
        assertFalse(exported.contains("Lin"));
        assertTrue(exported.contains("Ada"));
        assertTrue(exported.contains("Bea"));
    }

    @Test void insertAndUpdateEditTheKeyInPlace() {
        Database database = people();
        run(database, "CREATE INDEX id_idx ON people (id)");
        run(database, "DELETE FROM people WHERE id = 2");
        run(database, "INSERT INTO people VALUES (4, 'Mae')");
        assertEquals(4, database.table("people").slotCount());
        assertEquals(List.of(new Row(List.of("Mae"))), run(database, "SELECT name FROM people WHERE id = 4").rows());

        run(database, "UPDATE people SET name = 'Adah' WHERE id = 1");
        assertEquals(List.of(new Row(List.of("Adah"))), run(database, "SELECT name FROM people WHERE id = 1").rows());
        run(database, "UPDATE people SET id = 9 WHERE name = 'Bea'");
        assertTrue(run(database, "SELECT name FROM people WHERE id = 3").rows().isEmpty());
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE id = 9"));
        assertEquals(List.of(new Row(List.of("Bea"))), run(database, "SELECT name FROM people WHERE id = 9").rows());
    }

    @Test void uniqueSwapMovesEachKeyAndTheIndexFindsBoth() {
        Database database = new Database();
        run(database, "CREATE TABLE people (id INTEGER, tag INTEGER, name TEXT)");
        run(database, "INSERT INTO people VALUES (1, 2, 'Ada'), (2, 1, 'Lin')");
        run(database, "CREATE UNIQUE INDEX id_idx ON people (id)");
        run(database, "UPDATE people SET id = tag");

        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE id = 1"));
        assertEquals(List.of(new Row(List.of("Lin"))), run(database, "SELECT name FROM people WHERE id = 1").rows());
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE id = 2"));
        assertEquals(List.of(new Row(List.of("Ada"))), run(database, "SELECT name FROM people WHERE id = 2").rows());
    }

    @Test void uniqueCollisionWithAnUntouchedRowKeepsBothKeys() {
        Database database = people();
        run(database, "CREATE UNIQUE INDEX id_idx ON people (id)");
        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class,
                () -> run(database, "UPDATE people SET id = 2 WHERE id = 1"));
        assertTrue(duplicate.getMessage().contains("id"));
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE id = 1"));
        assertEquals(List.of(new Row(List.of("Ada"))), run(database, "SELECT name FROM people WHERE id = 1").rows());
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE id = 2"));
        assertEquals(List.of(new Row(List.of("Lin"))), run(database, "SELECT name FROM people WHERE id = 2").rows());
    }

    @Test void rollbackRestoresAChangedKey() {
        Database database = people();
        run(database, "CREATE INDEX id_idx ON people (id)");
        run(database, "BEGIN");
        run(database, "UPDATE people SET id = 9 WHERE name = 'Bea'");
        run(database, "ROLLBACK");
        assertTrue(database.log().isEmpty());
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE id = 3"));
        assertEquals(List.of(new Row(List.of("Bea"))), run(database, "SELECT name FROM people WHERE id = 3").rows());
        assertTrue(run(database, "SELECT name FROM people WHERE id = 9").rows().isEmpty());
    }

    @Test void deleteDropsTheRowFromAJoin() {
        Database database = people();
        run(database, "CREATE INDEX id_idx ON people (id)");
        run(database, "CREATE TABLE orders (person_id INTEGER, item TEXT)");
        run(database, "INSERT INTO orders VALUES (1, 'pen'), (2, 'cap'), (3, 'ink')");
        run(database, "DELETE FROM people WHERE id = 2");

        Table joined = run(database,
                "SELECT people.name, orders.item FROM people JOIN orders ON people.id = orders.person_id");
        assertEquals(List.of(new Row(List.of("Ada", "pen")), new Row(List.of("Bea", "ink"))), joined.rows());
    }

    @Test void movingAnEarlierRowOntoAKeyKeepsSlotOrder() {
        Database database = people();
        run(database, "CREATE INDEX id_idx ON people (id)");
        run(database, "UPDATE people SET id = 3 WHERE id = 1");
        assertEquals(List.of(1, 0, 2), database.index("people", "id").orElseThrow().positionsInKeyOrder());
    }

    @Test void rejectedKeyKeepsThePreviousRows() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("v", ColumnType.TEXT)),
                List.of(new Row(List.of(1L)))));
        run(database, "CREATE INDEX v_idx ON data (v)");
        IllegalArgumentException mixed = assertThrows(IllegalArgumentException.class,
                () -> run(database, "INSERT INTO data VALUES ('x')"));
        assertTrue(mixed.getMessage().contains("mixed types"));
        assertEquals(List.of(new Row(List.of(1L))), run(database, "SELECT * FROM data").rows());

        run(database, "CREATE TABLE nums (n DOUBLE)");
        run(database, "INSERT INTO nums VALUES (1)");
        run(database, "CREATE INDEX n_idx ON nums (n)");
        InsertPlan nan = new InsertPlan("nums", List.of(), List.of(
                List.of(new LiteralAst(2L)), List.of(new LiteralAst(Double.NaN))));
        IllegalArgumentException nonFinite = assertThrows(IllegalArgumentException.class,
                () -> new SimpleEvaluator().evaluate(nan, database));
        assertTrue(nonFinite.getMessage().contains("non-finite"));
        assertEquals(List.of(new Row(List.of(1L))), run(database, "SELECT * FROM nums").rows());
    }

    @Test void rollbackRestoresTheDeletedSlotAndItsIndexEntry() {
        Database database = people();
        run(database, "CREATE INDEX id_idx ON people (id)");
        run(database, "BEGIN");
        run(database, "DELETE FROM people WHERE id = 2");
        run(database, "ROLLBACK");
        assertEquals(3, database.table("people").slotCount());
        assertTrue(database.table("people").present(1));
        assertInstanceOf(IndexScanPlan.class, access(database, "SELECT name FROM people WHERE id = 2"));
        assertEquals(List.of(new Row(List.of("Lin"))), run(database, "SELECT name FROM people WHERE id = 2").rows());
    }

    private static Database people() {
        Database database = new Database();
        run(database, "CREATE TABLE people (id INTEGER, name TEXT)");
        run(database, "INSERT INTO people VALUES (1, 'Ada'), (2, 'Lin'), (3, 'Bea')");
        return database;
    }
}
