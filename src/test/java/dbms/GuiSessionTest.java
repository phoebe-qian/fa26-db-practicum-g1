package dbms;

import dbms.data.Column;
import dbms.data.ColumnType;
import dbms.data.Database;
import dbms.data.Row;
import dbms.data.Table;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuiSessionTest {
    @Test void cutFirstRemovesOneStatementAndKeepsTheTail() {
        StatementBox.Cut cut = StatementBox.cutFirst("""
                SELECT *
                FROM data;
                SELECT name FROM data;""");
        assertEquals("SELECT *\nFROM data", cut.statement());
        assertEquals("SELECT name FROM data;", cut.rest());

        StatementBox.Cut only = StatementBox.cutFirst("SELECT 1");
        assertEquals("SELECT 1", only.statement());
        assertEquals("", only.rest());
        assertEquals("", StatementBox.cutFirst("  ;  \n").statement());
    }

    @Test void restoreReturnsToTheLaunchTablesAndDropsIndexes() {
        Database database = new Database();
        Table data = new Table(List.of(new Column("name", ColumnType.TEXT)), List.of(new Row(List.of("Rachel"))));
        database.addTable("data", data);
        Map<String, Table> launched = database.capture();

        database.addTable("people", new Table(List.of(new Column("id", ColumnType.INTEGER)), List.of()));
        database.createIndex("name_idx", "data", "name", false);
        database.begin();
        database.replaceTable("data", new Table(List.of(new Column("name", ColumnType.TEXT)), List.of()));

        database.restore(launched);

        assertEquals(List.of("data"), database.tableNames());
        assertEquals(List.of(new Row(List.of("Rachel"))), database.table("data").rows());
        assertTrue(database.index("data", "name").isEmpty());
        database.begin();
        database.rollback();
    }
}
