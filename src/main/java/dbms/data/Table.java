package dbms.data;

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

    /** Same rows, with every column renamed "tableName.column". Used to build join schemas. */
    public Table qualifiedBy(String tableName) {
        return new Table(schema.stream()
                .map(c -> new Column(tableName + "." + c.name(), c.type())).toList(), rows);
    }

    public int columnIndex(String name) { return columnIndex(null, name); }

    public int columnIndex(String qualifier, String name) {
        if (qualifier != null) {
            int exact = indexOf(qualifier + "." + name);
            if (exact >= 0) return exact;
            // Deliberate leniency: single-table schemas aren't prefixed, so "data.age" falls back
            // to "age". Joined schemas are fully prefixed, so this never fires for them.
            int plain = indexOf(name);
            if (plain >= 0) return plain;
            throw new IllegalArgumentException("Unknown column: " + qualifier + "." + name);
        }
        int exact = indexOf(name);
        if (exact >= 0) return exact;             // unprefixed schemas behave exactly as before
        String suffix = "." + name.toLowerCase();
        int found = -1;
        for (int i = 0; i < schema.size(); i++) {
            if (schema.get(i).name().toLowerCase().endsWith(suffix)) {
                if (found >= 0) throw new IllegalArgumentException("Ambiguous column: " + name);
                found = i;
            }
        }
        if (found < 0) throw new IllegalArgumentException("Unknown column: " + name);
        return found;
    }

    private int indexOf(String exactName) {
        for (int i = 0; i < schema.size(); i++) {
            if (schema.get(i).name().equalsIgnoreCase(exactName)) return i;
        }
        return -1;
    }

    @Override public String toString() {
        String header = schema.stream().map(Column::name).collect(Collectors.joining(" | "));
        String body = rows.stream().map(row -> row.values().stream()
                .map(String::valueOf).collect(Collectors.joining(" | ")))
                .collect(Collectors.joining(System.lineSeparator()));
        return body.isEmpty() ? header : header + System.lineSeparator() + body;
    }
}
