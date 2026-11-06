package dbms.data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class Database {
    private record IndexDefinition(String name, String tableName, String column, boolean unique) {}

    private final Map<String, Table> tables = new LinkedHashMap<>();
    /** Index name and column, kept even when a later write rebuilds the tree. */
    private final Map<String, IndexDefinition> definitions = new LinkedHashMap<>();
    private final Map<String, ColumnIndex> trees = new LinkedHashMap<>();
    private final List<CommitRecord> log = new ArrayList<>();
    private final List<String> changes = new ArrayList<>();
    /** The tables as of BEGIN; null when no transaction is open. */
    private Map<String, Table> snapshot;
    /** The index definitions as of BEGIN; null when no transaction is open. */
    private Map<String, IndexDefinition> snapshotDefinitions;
    private long transactionId;

    public void addTable(String name, Table table) {
        tables.put(name.toLowerCase(), table);
    }

    public Table table(String name) {
        Table table = tables.get(name.toLowerCase());
        if (table == null) throw new IllegalArgumentException("Table \"" + name + "\" does not exist");
        return table;
    }

    public boolean hasTable(String name) { return tables.containsKey(name.toLowerCase()); }

    public List<String> tableNames() { return List.copyOf(tables.keySet()); }

    /** The tables as they are now. The caller can pass this back to {@link #restore}. */
    public Map<String, Table> capture() {
        return new LinkedHashMap<>(tables);
    }

    /**
     * Puts these tables back and drops every index, committed record, and open transaction.
     * Used by the window's Clear button to return to the tables loaded at startup.
     */
    public void restore(Map<String, Table> launched) {
        tables.clear();
        tables.putAll(launched);
        definitions.clear();
        trees.clear();
        log.clear();
        changes.clear();
        snapshot = null;
        snapshotDefinitions = null;
    }

    /**
     * Installs {@code table} and rebuilds each of its index trees first. A column that can no longer be
     * ordered leaves the previous table and trees in place.
     */
    public void replaceTable(String name, Table table) {
        String key = name.toLowerCase();
        table(name);
        Map<String, ColumnIndex> rebuilt = treesFor(key, table);
        tables.put(key, table);
        trees.putAll(rebuilt);
    }

    /** The built tree for this column, when a definition names it. */
    public Optional<ColumnIndex> index(String tableName, String column) {
        return find(tableName, column).map(definition -> trees.get(definition.name().toLowerCase()));
    }

    /** The index name on this column, when one was created. */
    public Optional<String> indexName(String tableName, String column) {
        return find(tableName, column).map(IndexDefinition::name);
    }

    /** Stores the definition and builds its tree. A second index on the same column is an error. */
    public void createIndex(String name, String tableName, String column, boolean unique) {
        String key = name.toLowerCase();
        if (definitions.containsKey(key)) {
            throw new IllegalArgumentException("Index \"" + name + "\" already exists");
        }
        Table table = table(tableName);
        int position = table.columnIndex(column);
        if (find(tableName, column).isPresent()) {
            throw new IllegalArgumentException(
                    "Column \"" + column + "\" of table \"" + tableName + "\" already has an index");
        }
        ColumnIndex tree = new ColumnIndex(table, position, unique);
        definitions.put(key, new IndexDefinition(name, tableName, column, unique));
        trees.put(key, tree);
    }

    /**
     * Installs {@code updated} after editing each of the table's indexes in place.
     * A rejected key leaves the previous table and trees in place. {@code previous} is null for an
     * inserted slot. {@code next} is null for a slot that is now skipped.
     */
    public void applyWrite(String name, Table updated, List<Write> writes) {
        table(name);
        List<Runnable> undo = new ArrayList<>();
        try {
            // Drop every old key before inserting any new one, so a row may take a key
            // that another row in this same statement is leaving.
            for (Write write : writes) edit(name, write, undo, false);
            for (Write write : writes) edit(name, write, undo, true);
        } catch (RuntimeException failure) {
            for (int i = undo.size() - 1; i >= 0; i--) undo.get(i).run();
            throw failure;
        }
        tables.put(name.toLowerCase(), updated);
    }

    /** One slot an insert, update, or delete touched. */
    public record Write(int position, Row previous, Row next) {}

    /** Drops the named index and returns the column it covered. */
    public String dropIndex(String name) {
        IndexDefinition definition = definitions.remove(name.toLowerCase());
        if (definition == null) throw new IllegalArgumentException("Index \"" + name + "\" does not exist");
        trees.remove(name.toLowerCase());
        return definition.column();
    }

    /** Opens a transaction by saving a copy of the tables and index definitions. */
    public void begin() {
        if (snapshot != null) {
            throw new IllegalArgumentException("A transaction is already open; concurrent transactions are not supported");
        }
        snapshot = new LinkedHashMap<>(tables);
        snapshotDefinitions = new LinkedHashMap<>(definitions);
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
        snapshotDefinitions = null;
    }

    /** Restores the tables and index definitions saved at BEGIN, then rebuilds the trees. */
    public void rollback() {
        requireTransaction("ROLLBACK");
        Map<String, ColumnIndex> rebuilt = new LinkedHashMap<>();
        for (IndexDefinition definition : snapshotDefinitions.values()) {
            Table table = snapshot.get(definition.tableName().toLowerCase());
            rebuilt.put(definition.name().toLowerCase(), tree(table, definition));
        }
        tables.clear();
        tables.putAll(snapshot);
        definitions.clear();
        definitions.putAll(snapshotDefinitions);
        trees.clear();
        trees.putAll(rebuilt);
        snapshot = null;
        snapshotDefinitions = null;
    }

    /** The committed records, oldest first. */
    public List<CommitRecord> log() { return List.copyOf(log); }

    /** {@code insert} is the second pass. The first pass only removes keys this statement is leaving. */
    private void edit(String tableName, Write write, List<Runnable> undo, boolean insert) {
        for (IndexDefinition definition : definitions.values()) {
            if (!definition.tableName().equalsIgnoreCase(tableName)) continue;
            ColumnIndex tree = trees.get(definition.name().toLowerCase());
            int column = table(tableName).columnIndex(definition.column());
            Object previous = write.previous() == null ? null : write.previous().valueAt(column);
            Object next = write.next() == null ? null : write.next().valueAt(column);
            if (write.previous() != null && write.next() != null && sameKey(previous, next)) continue;
            if (!insert && write.previous() != null) {
                tree.remove(previous, write.position());
                Object removed = previous;
                undo.add(() -> tree.add(removed, write.position(), definition.column()));
            }
            if (insert && write.next() != null) {
                tree.add(next, write.position(), definition.column());
                Object added = next;
                undo.add(() -> tree.remove(added, write.position()));
            }
        }
    }

    /** The index treats 30 and 30.0 as one key. NULL matches only NULL. */
    private static boolean sameKey(Object left, Object right) {
        if (NullValue.isNull(left) || NullValue.isNull(right)) return NullValue.isNull(left) && NullValue.isNull(right);
        try {
            return Values.compare(left, right) == 0;
        } catch (IllegalArgumentException incompatible) {
            return false;
        }
    }

    private Optional<IndexDefinition> find(String tableName, String column) {
        return definitions.values().stream()
                .filter(definition -> definition.tableName().equalsIgnoreCase(tableName)
                        && definition.column().equalsIgnoreCase(column))
                .findFirst();
    }

    /** Trees for the indexes of {@code tableKey}, built against {@code table} and not yet installed. */
    private Map<String, ColumnIndex> treesFor(String tableKey, Table table) {
        Map<String, ColumnIndex> rebuilt = new LinkedHashMap<>();
        for (IndexDefinition definition : definitions.values()) {
            if (!definition.tableName().equalsIgnoreCase(tableKey)) continue;
            rebuilt.put(definition.name().toLowerCase(), tree(table, definition));
        }
        return rebuilt;
    }

    private static ColumnIndex tree(Table table, IndexDefinition definition) {
        return new ColumnIndex(table, table.columnIndex(definition.column()), definition.unique());
    }

    private void requireTransaction(String command) {
        if (snapshot == null) throw new IllegalArgumentException(command + " requires an open transaction");
    }
}
