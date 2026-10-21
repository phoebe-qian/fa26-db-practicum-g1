package dbms.data;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Database {
    private final IndexMode indexMode;
    private final Map<String, Table> tables = new LinkedHashMap<>();
    private final Map<String, ColumnIndex[]> indexes = new LinkedHashMap<>();

    public Database() { this(IndexMode.LAZY); }

    public Database(IndexMode indexMode) { this.indexMode = indexMode; }

    public void addTable(String name, Table table) {
        String key = name.toLowerCase();
        tables.put(key, table);
        remember(key, table);
    }

    public Table table(String name) {
        Table table = tables.get(name.toLowerCase());
        if (table == null) throw new IllegalArgumentException("Table \"" + name + "\" does not exist");
        return table;
    }

    public boolean hasTable(String name) { return tables.containsKey(name.toLowerCase()); }

    public List<String> tableNames() { return List.copyOf(tables.keySet()); }

    public void replaceTable(String name, Table table) {
        table(name);
        String key = name.toLowerCase();
        tables.put(key, table);
        remember(key, table);
    }

    public ColumnIndex index(String tableName, String column) {
        Table table = table(tableName);
        int position = table.columnIndex(column);
        ColumnIndex[] columns = indexes.get(tableName.toLowerCase());
        if (columns[position] == null) {
            columns[position] = indexMode == IndexMode.NONE
                    ? ColumnIndex.DISABLED : new ColumnIndex(table, position);
        }
        return columns[position];
    }

    /** Drops any index for this table. {@link IndexMode#ALL} rebuilds one immediately. */
    private void remember(String key, Table table) {
        ColumnIndex[] columns = new ColumnIndex[table.schema().size()];
        indexes.put(key, columns);
        if (indexMode == IndexMode.ALL) {
            for (int i = 0; i < columns.length; i++) columns[i] = new ColumnIndex(table, i);
        }
    }
}
