package dbms.data;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class CsvExporter {
    public void export(Table table, Path path) throws IOException {
        try (CSVPrinter printer = new CSVPrinter(
                Files.newBufferedWriter(path, StandardCharsets.UTF_8), CSVFormat.DEFAULT)) {
            printer.printRecord(table.schema().stream().map(Column::name).toList());
            for (Row row : table.rows()) {
                List<Object> values = row.values().stream()
                        .map(value -> NullValue.isNull(value) ? "" : value)
                        .toList();
                printer.printRecord(values);
            }
        }
    }
}