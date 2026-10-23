package dbms.data;

import java.io.IOException;
import java.nio.file.Path;

/** Loads a CSV into a named table and writes a table back out. The window and the terminal both use this. */
public final class CsvTables {
    public void importTable(Database database, String tableName, Path csvPath, boolean replace) throws IOException {
        Table loaded = new CsvLoader().load(csvPath);
        if (!database.hasTable(tableName)) {
            database.addTable(tableName, loaded);
            return;
        }
        if (!replace) throw new IllegalArgumentException("Table \"" + tableName + "\" already exists");
        database.replaceTable(tableName, loaded);
    }

    public void exportTable(Database database, String tableName, Path csvPath) throws IOException {
        new CsvExporter().export(database.table(tableName), csvPath);
    }
}
