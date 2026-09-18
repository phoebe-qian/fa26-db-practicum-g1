package edu.cornell.cs4321.dbms.data;

import java.util.List;
import java.util.stream.Collectors;

public record Table(List<Column> schema, List<Row> rows) {
    public Table {
        schema = List.copyOf(schema);
        rows = List.copyOf(rows);
        for (Row row : rows) {
            if (row.values().size() != schema.size()) {
                throw new IllegalArgumentException("Every row must match the schema width");
            }
        }
    }

    public int columnIndex(String name) {
        for (int i = 0; i < schema.size(); i++) {
            if (schema.get(i).name().equalsIgnoreCase(name)) return i;
        }
        throw new IllegalArgumentException("Unknown column: " + name);
    }

    @Override public String toString() {
        String header = schema.stream().map(Column::name).collect(Collectors.joining(" | "));
        String body = rows.stream().map(row -> row.values().stream()
                .map(String::valueOf).collect(Collectors.joining(" | ")))
                .collect(Collectors.joining(System.lineSeparator()));
        return body.isEmpty() ? header : header + System.lineSeparator() + body;
    }
}
