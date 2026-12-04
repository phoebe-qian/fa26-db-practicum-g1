package dbms;

import dbms.data.CsvLoader;
import dbms.data.NullValue;
import dbms.data.Table;
import dbms.data.Column;
import dbms.data.ColumnType;
import dbms.data.Database;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CsvLoaderTest {
    @Test void emptyCellLoadsAsNull(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("nulls.csv");
        Files.writeString(file, "name,age\nAda,30\nLin,\n");
        Table table = new CsvLoader().load(file);
        assertEquals(2, table.rows().size());
        assertEquals(NullValue.INSTANCE, table.rows().get(1).valueAt(1));
    }

    @Test void infersColumnTypes(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("types.csv");
        Files.writeString(file, "id,price,mixed,name,empty\n1,1.5,1,Ada,\n2,2.5,2.5,Lin,\n");
        assertEquals(List.of(
                new Column("id", ColumnType.INTEGER), new Column("price", ColumnType.DOUBLE),
                new Column("mixed", ColumnType.DOUBLE), new Column("name", ColumnType.TEXT),
                new Column("empty", ColumnType.INTEGER)), new CsvLoader().load(file).schema());
    }

    @Test void textWinsOverNumbersAndNullsAreSkipped(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("text.csv");
        Files.writeString(file, "a,b,c\n1,2.5,\nx,y,7\n3,,8.5\n");
        assertEquals(List.of(ColumnType.TEXT, ColumnType.TEXT, ColumnType.DOUBLE),
                new CsvLoader().load(file).schema().stream().map(Column::type).toList());
    }

    @Test void headerOnlyCsvLoadsWithDefaultTypes(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("header.csv");
        Files.writeString(file, "a,b\n");
        Table table = new CsvLoader().load(file);
        assertTrue(table.rows().isEmpty());
        assertEquals(List.of("a", "b"), table.schema().stream().map(Column::name).toList());
    }

    @Test void shortRowStillGetsTypeAndNull(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("short.csv");
        Files.writeString(file, "name,age\nAda\n");
        Table table = new CsvLoader().load(file);
        assertEquals(NullValue.INSTANCE, table.rows().get(0).valueAt(1));
        assertEquals(ColumnType.TEXT, table.schema().get(0).type());
    }

    @Test void inferredTypesCanBeStoredOnPages(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("mixed.csv");
        Files.writeString(file, "a,b,c\n1,2.5,\nx,y,7\n3,,8.5\n");
        Table table = new CsvLoader().load(file);

        assertEquals("1", table.rows().get(0).valueAt(0));
        assertEquals("2.5", table.rows().get(0).valueAt(1));
        assertEquals(7.0, table.rows().get(1).valueAt(2));

        try (var db = Database.temporary(1)) {
            db.addTable("data", table);
            assertEquals(table, db.table("data"));
        }
    }
}