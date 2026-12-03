package dbms.data;

import java.util.List;

/** Immutable schema constraints, independent of index definitions. */
public record TableConstraints(List<String> primaryKey, List<ForeignKey> foreignKeys) {
    public TableConstraints {
        primaryKey = List.copyOf(primaryKey);
        foreignKeys = List.copyOf(foreignKeys);
    }

    public record ForeignKey(List<String> columns, String parentTable, List<String> parentColumns) {
        public ForeignKey {
            columns = List.copyOf(columns);
            parentColumns = List.copyOf(parentColumns);
        }
    }
}
