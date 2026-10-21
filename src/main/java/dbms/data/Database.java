package dbms.data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Database {
    private final IndexMode indexMode;
    private final Map<String, Table> tables = new LinkedHashMap<>();
    private final Map<String, ColumnIndex[]> indexes = new LinkedHashMap<>();
    private final List<CommitRecord> log = new ArrayList<>();
    private final List<String> changes = new ArrayList<>();
    /** The tables as of BEGIN; null when no transaction is open. */
    private Map<String, Table> snapshot;
    private long transactionId;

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

    /** Opens a transaction by saving a copy of the tables; errors if one is already open. */
    public void begin() {
        if (snapshot != null) {
            throw new IllegalArgumentException("A transaction is already open; concurrent transactions are not supported");
        }
        snapshot = new LinkedHashMap<>(tables);
        changes.clear();
        transactionId++;
    }

    /** Notes a change for the open transaction's commit record; changes outside a transaction are not logged. */
    public void recordChange(String change) {
        if (snapshot != null) changes.add(change);
    }

    /** Keeps the open transaction's changes and appends its record to the log. */
    public void commit() {
        requireTransaction("COMMIT");
        log.add(new CommitRecord(transactionId, changes));
        snapshot = null;
    }

    /** Restores the tables saved at BEGIN and drops indexes that described the discarded rows. */
    public void rollback() {
        requireTransaction("ROLLBACK");
        tables.clear();
        tables.putAll(snapshot);
        indexes.clear();
        for (Map.Entry<String, Table> entry : tables.entrySet()) {
            remember(entry.getKey(), entry.getValue());
        }
        snapshot = null;
    }

    /** The committed records, oldest first. */
    public List<CommitRecord> log() { return List.copyOf(log); }

    private void requireTransaction(String command) {
        if (snapshot == null) throw new IllegalArgumentException(command + " requires an open transaction");
    }
}
