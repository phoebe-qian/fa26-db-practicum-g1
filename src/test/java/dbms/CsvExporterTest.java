package dbms;

import dbms.data.Column;
import dbms.data.ColumnType;
import dbms.data.CsvLoader;
import dbms.data.CsvTables;
import dbms.data.Database;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Table;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CsvExporterTest {
    @Test void replCommandExportsTableToQuotedPathAsReloadableCsv(@TempDir Path dir) throws IOException {
        Table table = new Table(
                List.of(new Column("name", ColumnType.TEXT), new Column("age", ColumnType.INTEGER)),
                List.of(new Row(List.of("Ada, Lovelace", 36L)), new Row(List.of("Lin", NullValue.INSTANCE))));
        Database database = new Database();
        database.addTable("people", table);
        Path file = dir.resolve("people export.csv");

        assertTrue(Main.handleCsvCommand("EXPORT people TO \"" + file + "\";", database));

        Table exported = new CsvLoader().load(file);
        assertEquals("Ada, Lovelace", exported.rows().get(0).valueAt(0));
        assertEquals(36L, exported.rows().get(0).valueAt(1));
        assertEquals(NullValue.INSTANCE, exported.rows().get(1).valueAt(1));
    }

    @Test void replCommandImportsCsvIntoANewTable(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("people.csv");
        Files.writeString(file, "name,age\nAda,36\n");
        Database database = new Database();

        assertTrue(Main.handleCsvCommand("IMPORT \"" + file + "\" TO people;", database));

        Table table = database.table("people");
        assertEquals("Ada", table.rows().get(0).valueAt(0));
        assertEquals(36L, table.rows().get(0).valueAt(1));
        assertThrows(IllegalArgumentException.class,
                () -> Main.handleCsvCommand("IMPORT \"" + file + "\" TO people", database));
        assertEquals(1, database.table("people").rows().size());
    }

    @Test void importReplacesAnExistingTableOnlyWhenAsked(@TempDir Path dir) throws IOException {
        Path first = dir.resolve("first.csv");
        Path second = dir.resolve("second.csv");
        Files.writeString(first, "name\nAda\n");
        Files.writeString(second, "name\nLin\n");
        Database database = new Database();
        CsvTables tables = new CsvTables();

        tables.importTable(database, "people", first, false);
        assertThrows(IllegalArgumentException.class, () -> tables.importTable(database, "people", second, false));
        assertEquals("Ada", database.table("people").rows().get(0).valueAt(0));

        tables.importTable(database, "people", second, true);
        assertEquals("Lin", database.table("people").rows().get(0).valueAt(0));
    }
}