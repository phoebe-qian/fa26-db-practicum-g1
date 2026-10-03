package dbms.data;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class CsvLoader {
    public Table load(Path path) throws IOException {
        CSVFormat format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build();
        try (CSVParser parser = CSVParser.parse(path, StandardCharsets.UTF_8, format)) {
            List<Column> columns = parser.getHeaderNames().stream().map(Column::new).toList();
            List<Row> rows = new ArrayList<>();
            for (CSVRecord record : parser) {
                List<Object> values = new ArrayList<>();
                // Loop by column count so a short line like "Ada" still gets a NULL for the missing cell.
                for (int i = 0; i < columns.size(); i++) {
                    values.add(record.isSet(i) ? parseValue(record.get(i)) : NullValue.INSTANCE);
                }
                rows.add(new Row(values));
            }
            return new Table(columns, rows);
        }
    }

    private Object parseValue(String value) {
        if (value == null || value.isBlank()) return NullValue.INSTANCE;
        try { return Long.valueOf(value); } catch (NumberFormatException ignored) { }
        try { return Double.valueOf(value); } catch (NumberFormatException ignored) { }
        return value;
    }
}
