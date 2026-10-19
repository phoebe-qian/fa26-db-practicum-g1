package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CreateTableTest {
    private static final List<Column> PEOPLE_SCHEMA = List.of(
            new Column("name", ColumnType.TEXT), new Column("age", ColumnType.INTEGER));

    private static Table run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
    }

    @Test void createRegistersEmptyTableWithDeclaredSchema() {
        Database database = new Database();
        assertFalse(database.hasTable("people"));
        Table created = run(database, "CREATE TABLE people (name TEXT, age INTEGER)");
        assertTrue(database.hasTable("people"));
        assertEquals(PEOPLE_SCHEMA, database.table("people").schema());
        assertTrue(database.table("people").rows().isEmpty());
        assertEquals(PEOPLE_SCHEMA, created.schema());
        assertTrue(created.rows().isEmpty());
    }

    @Test void createdTableCanBeQueried() {
        Database database = new Database();
        run(database, "CREATE TABLE people (name TEXT, age INTEGER)");
        Table all = run(database, "SELECT * FROM people");
        assertEquals(PEOPLE_SCHEMA, all.schema());
        assertTrue(all.rows().isEmpty());
        assertTrue(run(database, "SELECT * FROM people WHERE age > 21").rows().isEmpty());
        assertTrue(run(database, "SELECT DISTINCT name FROM people").rows().isEmpty());
    }

    @Test void projectionKeepsDeclaredTypes() {
        Database database = new Database();
        run(database, "CREATE TABLE people (name TEXT, age INTEGER)");
        assertEquals(List.of(new Column("age", ColumnType.INTEGER)),
                run(database, "SELECT age FROM people").schema());
    }

    @Test void projectingUnknownColumnFailsEvenWhenTableIsEmpty() {
        Database database = new Database();
        run(database, "CREATE TABLE people (name TEXT, age INTEGER)");
        assertThrows(IllegalArgumentException.class, () -> run(database, "SELECT nope FROM people"));
    }

    @Test void tableNamesAreCaseInsensitive() {
        Database database = new Database();
        run(database, "CREATE TABLE People (name TEXT)");
        assertTrue(database.hasTable("PEOPLE"));
        assertEquals(1, run(database, "SELECT * FROM people").schema().size());
    }

    @Test void rejectsDuplicateTableAndKeepsOriginal() {
        Database database = new Database();
        run(database, "CREATE TABLE people (name TEXT, age INTEGER)");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> run(database, "CREATE TABLE People (other DOUBLE)"));
        assertTrue(error.getMessage().contains("already exists"));
        assertEquals(PEOPLE_SCHEMA, database.table("people").schema());
    }

    @Test void cannotReplaceExistingCsvTable() {
        Database database = new Database();
        Table csv = new Table(List.of(new Column("x", ColumnType.INTEGER)), List.of(new Row(List.of(1L))));
        database.addTable("data", csv);
        assertThrows(IllegalArgumentException.class, () -> run(database, "CREATE TABLE data (y TEXT)"));
        assertSame(csv, database.table("data"));
        assertEquals(1, run(database, "SELECT * FROM data").rows().size());
    }

    @Test void rejectedCreateDoesNotRegisterATable() {
        Database database = new Database();
        assertThrows(IllegalArgumentException.class, () -> run(database, "CREATE TABLE t (a INT, a INT)"));
        assertThrows(IllegalArgumentException.class, () -> run(database, "CREATE TABLE t (a BOOLEAN)"));
        assertFalse(database.hasTable("t"));
    }

    @Test void createdTablesAreIndependent() {
        Database database = new Database();
        run(database, "CREATE TABLE a (x INT)");
        run(database, "CREATE TABLE b (y TEXT, z DOUBLE)");
        assertEquals(1, run(database, "SELECT * FROM a").schema().size());
        assertEquals(List.of(new Column("y", ColumnType.TEXT), new Column("z", ColumnType.DOUBLE)),
                run(database, "SELECT * FROM b").schema());
    }

    @Test void columnRequiresNameAndType() {
        assertThrows(NullPointerException.class, () -> new Column(null, ColumnType.TEXT));
        assertThrows(NullPointerException.class, () -> new Column("a", null));
    }

    @Test void insertAndUpdateEnforceDeclaredTypes() {
        Database database = new Database();
        run(database, "CREATE TABLE people (name TEXT, age INTEGER, score DOUBLE)");
        run(database, "INSERT INTO people (name, age, score) VALUES ('Ada', 30, 1.5), ('Lin', NULL, 2)");
        assertEquals(List.of(
                new Row(List.of("Ada", 30L, 1.5)),
                new Row(List.of("Lin", NullValue.INSTANCE, 2L))),
                run(database, "SELECT * FROM people").rows());

        assertThrows(IllegalArgumentException.class,
                () -> run(database, "INSERT INTO people (name, age) VALUES ('Bea', 'nope')"));
        assertThrows(IllegalArgumentException.class,
                () -> run(database, "UPDATE people SET age = 1.5 WHERE name = 'Ada'"));
        assertEquals(List.of(
                new Row(List.of("Ada", 30L, 1.5)),
                new Row(List.of("Lin", NullValue.INSTANCE, 2L))),
                run(database, "SELECT * FROM people").rows());

        run(database, "UPDATE people SET age = 31 WHERE name = 'Ada'");
        assertEquals(List.of(new Row(List.of("Ada", 31L))),
                run(database, "SELECT name, age FROM people WHERE name = 'Ada'").rows());
    }

    @Test void databaseHasTableIsCaseInsensitive() {
        Database database = new Database();
        assertFalse(database.hasTable("data"));
        database.addTable("Data", new Table(List.of(), List.of()));
        assertTrue(database.hasTable("data"));
        assertTrue(database.hasTable("DATA"));
    }
}
