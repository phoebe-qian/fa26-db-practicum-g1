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
            List<String> names = parser.getHeaderNames();
            List<Row> rows = new ArrayList<>();
            for (CSVRecord record : parser) {
                List<Object> values = new ArrayList<>();
                // Loop by column count so a short line like "Ada" still gets a NULL for the missing cell.
                for (int i = 0; i < names.size(); i++) {
                    values.add(record.isSet(i) ? parseValue(record.get(i)) : NullValue.INSTANCE);
                }
                rows.add(new Row(values));
            }
            List<Column> columns = new ArrayList<>();
                for (int i = 0; i < names.size(); i++) columns.add(new Column(names.get(i), inferType(rows, i)));
            for (int r = 0; r < rows.size(); r++) {
                List<Object> values = new ArrayList<>(rows.get(r).values());
                for (int c = 0; c < columns.size(); c++) {
                    Object value = values.get(c);
                    if (NullValue.isNull(value)) continue;
                    if (columns.get(c).type() == ColumnType.TEXT && value instanceof Number) {
                        values.set(c, value.toString());
                    } else if (columns.get(c).type() == ColumnType.DOUBLE && value instanceof Long number) {
                        values.set(c, number.doubleValue());
                    }
                }
                rows.set(r, new Row(values));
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

    private ColumnType inferType(List<Row> rows, int column) {
        ColumnType type = ColumnType.INTEGER;
        for (Row row : rows) {
            Object value = row.valueAt(column);
            if (value instanceof String) return ColumnType.TEXT;
            if (value instanceof Double) type = ColumnType.DOUBLE;
        }
        return type;
    }
}