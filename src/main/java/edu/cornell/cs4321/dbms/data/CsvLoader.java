package edu.cornell.cs4321.dbms.data;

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
                record.forEach(value -> values.add(parseValue(value)));
                rows.add(new Row(values));
            }
            return new Table(columns, rows);
        }
    }

    private Object parseValue(String value) {
        try { return Long.valueOf(value); } catch (NumberFormatException ignored) { }
        try { return Double.valueOf(value); } catch (NumberFormatException ignored) { }
        return value;
    }
}
