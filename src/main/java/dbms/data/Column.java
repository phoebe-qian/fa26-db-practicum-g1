package dbms.data;

import java.util.Objects;

public record Column(String name, ColumnType type) {
    public Column(String name) {
        this(name, ColumnType.TEXT);
    }

    public Column {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
    }
}
