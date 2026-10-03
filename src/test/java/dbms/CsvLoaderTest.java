package dbms;

import dbms.data.CsvLoader;
import dbms.data.NullValue;
import dbms.data.Table;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CsvLoaderTest {
    @Test void emptyCellLoadsAsNull(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("nulls.csv");
        Files.writeString(file, "name,age\nAda,30\nLin,\n");
        Table table = new CsvLoader().load(file);
        assertEquals(2, table.rows().size());
        assertEquals(NullValue.INSTANCE, table.rows().get(1).valueAt(1));
    }
}