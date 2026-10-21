package dbms.data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Database {
    private final Map<String, Table> tables = new LinkedHashMap<>();
    private final List<CommitRecord> log = new ArrayList<>();
    private final List<String> changes = new ArrayList<>();
    /** The tables as of BEGIN; null when no transaction is open. */
    private Map<String, Table> snapshot;
    private long transactionId;

    public void addTable(String name, Table table) { tables.put(name.toLowerCase(), table); }
    public Table table(String name) {
        Table table = tables.get(name.toLowerCase());
        if (table == null) throw new IllegalArgumentException("Table \"" + name + "\" does not exist");
        return table;
    }
    public boolean hasTable(String name) { return tables.containsKey(name.toLowerCase()); }
    public List<String> tableNames() { return List.copyOf(tables.keySet()); }
    public void replaceTable(String name, Table table) {
        table(name);
        tables.put(name.toLowerCase(), table);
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

    /** Restores the tables saved at BEGIN; the log gets no record. */
    public void rollback() {
        requireTransaction("ROLLBACK");
        tables.clear();
        tables.putAll(snapshot);
        snapshot = null;
    }

    /** The committed records, oldest first. */
    public List<CommitRecord> log() { return List.copyOf(log); }

    private void requireTransaction(String command) {
        if (snapshot == null) throw new IllegalArgumentException(command + " requires an open transaction");
    }
}
