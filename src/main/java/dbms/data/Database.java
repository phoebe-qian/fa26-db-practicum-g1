package dbms.data;

import dbms.storage.BufferPool;
import dbms.storage.FilePageStore;
import dbms.storage.PageStore;
import dbms.storage.TablePages;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The tables and indexes, the open transaction, and, after {@link #recover}, the durable log of committed changes. */
public final class Database implements AutoCloseable {
    /** What an index covers. Saved and logged instead of its tree, which can be rebuilt from the rows. */
    record IndexDefinition(String name, String tableName, String column, boolean unique) {}
    private record StoredTable(Table memory, TablePages.Reference pages) { }

    private final Map<String, StoredTable> tables = new LinkedHashMap<>();
    private final TablePages storage;
    private Path temporaryFile;
    private boolean closed;
    /** Index name and column, kept even when a later write rebuilds the tree. */
    private final Map<String, IndexDefinition> definitions = new LinkedHashMap<>();
    private final Map<String, ColumnIndex> trees = new LinkedHashMap<>();
    private final List<CommitRecord> log = new ArrayList<>();
    private final List<String> changes = new ArrayList<>();
    /** The tables as of BEGIN; null when no transaction is open. */
    private Map<String, StoredTable> snapshot;
    /** The index definitions as of BEGIN; null when no transaction is open. */
    private Map<String, IndexDefinition> snapshotDefinitions;
    private long transactionId;
    /** Where committed changes are made durable; null for a database that lives only in memory. */
    private RecoveryManager recovery;

    /** In-memory mode, retained for callers that supply immutable Table fixtures. */
    public Database() { storage = null; }

    /** Page-backed session catalog. This database owns and closes the supplied store. */
    public Database(PageStore store, int capacity) { storage = new TablePages(store, capacity); }

    /** Page-backed scratch storage; closing the database deletes its temporary file. */
    public static Database temporary(int capacity) throws IOException {
        if (capacity <= 0) throw new IllegalArgumentException("Buffer capacity must be positive");
        Path path = Files.createTempFile("dbms-pages-", ".db");
        try {
            Database database = new Database(new FilePageStore(path), capacity);
            database.temporaryFile = path;
            return database;
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(path); } catch (IOException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
    }

    public Optional<BufferPool.Statistics> bufferStatistics() {
        requireOpen();
        return storage == null ? Optional.empty() : Optional.of(storage.statistics());
    }

    /**
     * Rebuilds this database from the log at {@code logPath}, and from here on writes every committed change
     * there before installing it. Work that never committed before the crash is gone.
     */
    public void recover(Path logPath) throws IOException {
        requireOpen();
        RecoveryManager manager = new RecoveryManager(logPath);
        manager.recover(this::apply);
        for (IndexDefinition definition : definitions.values()) {
            Table table = load(tables.get(definition.tableName().toLowerCase()));
            trees.put(definition.name().toLowerCase(), tree(table, definition));
        }
        recovery = manager;
    }

    /** Adds a table under this name. Outside a transaction it is logged first. */
    public void addTable(String name, Table table) {
        requireOpen();
        logSingleChange(Map.of(name.toLowerCase(), table), definitions);
        tables.put(name.toLowerCase(), store(table));
        reclaimPages();
    }

    public Table table(String name) {
        requireOpen();
        StoredTable table = tables.get(name.toLowerCase());
        if (table == null) throw new IllegalArgumentException("Table \"" + name + "\" does not exist");
        return load(table);
    }

    public boolean hasTable(String name) { requireOpen(); return tables.containsKey(name.toLowerCase()); }

    public List<String> tableNames() { requireOpen(); return List.copyOf(tables.keySet()); }

    /** The tables as they are now. The caller can pass this back to {@link #restore}. */
    public Map<String, Table> capture() {
        requireOpen();
        Map<String, Table> captured = new LinkedHashMap<>();
        tables.forEach((name, table) -> captured.put(name, load(table)));
        return captured;
    }

    /**
     * Puts these tables back and drops every index, committed record, and open transaction.
     * Used by the window's Clear button to return to the tables loaded at startup.
     */
    public void restore(Map<String, Table> launched) {
        requireOpen();
        Map<String, StoredTable> restored = new LinkedHashMap<>();
        try {
            launched.forEach((name, table) -> restored.put(name, store(table)));
        } catch (RuntimeException e) {
            reclaimPages();
            throw e;
        }
        tables.clear();
        tables.putAll(restored);
        definitions.clear();
        trees.clear();
        log.clear();
        changes.clear();
        snapshot = null;
        snapshotDefinitions = null;
        reclaimPages();
    }

    /**
     * Installs {@code table} and rebuilds each of its index trees first. A column that can no longer be
     * ordered leaves the previous table and trees in place.
     */
    public void replaceTable(String name, Table table) {
        String key = name.toLowerCase();
        table(name);
        Map<String, ColumnIndex> rebuilt = treesFor(key, table);
        logSingleChange(Map.of(key, table), definitions);
        tables.put(key, store(table));
        trees.putAll(rebuilt);
        reclaimPages();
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
        Map<String, IndexDefinition> withIndex = new LinkedHashMap<>(definitions);
        withIndex.put(key, new IndexDefinition(name, tableName, column, unique));
        logSingleChange(Map.of(), withIndex);
        definitions.put(key, withIndex.get(key));
        trees.put(key, tree);
    }

    /**
     * Installs {@code updated} after editing each of the table's indexes in place.
     * A rejected key leaves the previous table and trees in place. {@code previous} is null for an
     * inserted slot. {@code next} is null for a slot that is now skipped.
     */
    public void applyWrite(String name, Table updated, List<Write> writes) {
        requireOpen();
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
        logSingleChange(Map.of(name.toLowerCase(), updated), definitions);
        tables.put(name.toLowerCase(), store(updated));
        reclaimPages();
    }

    /** One slot an insert, update, or delete touched. */
    public record Write(int position, Row previous, Row next) {}

    /** Drops the named index and returns the column it covered. */
    public String dropIndex(String name) {
        requireOpen();
        IndexDefinition definition = definitions.get(name.toLowerCase());
        if (definition == null) throw new IllegalArgumentException("Index \"" + name + "\" does not exist");
        Map<String, IndexDefinition> withoutIndex = new LinkedHashMap<>(definitions);
        withoutIndex.remove(name.toLowerCase());
        logSingleChange(Map.of(), withoutIndex);
        definitions.remove(name.toLowerCase());
        trees.remove(name.toLowerCase());
        return definition.column();
    }

    /** Opens a transaction by saving a copy of the tables and index definitions. */
    public void begin() {
        requireOpen();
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
        requireOpen();
        if (snapshot != null) changes.add(change);
    }

    /**
     * Keeps the open transaction's changes and appends its record to the log. With a recovery log, the changes are
     * durable first; if that write fails, the transaction stays open and nothing is committed.
     */
    public void commit() {
        requireTransaction("COMMIT");
        if (recovery != null) {
            Map<String, Table> changed = new LinkedHashMap<>();
            for (Map.Entry<String, StoredTable> table : tables.entrySet()) {
                if (snapshot.get(table.getKey()) != table.getValue()) changed.put(table.getKey(), load(table.getValue()));
            }
            append(new RecoveryManager.Entry(transactionId, changes, changed, definitions.values()));
        }
        log.add(new CommitRecord(transactionId, changes));
        snapshot = null;
        snapshotDefinitions = null;
        reclaimPages();
    }

    /** Restores the tables and index definitions saved at BEGIN, then rebuilds the trees. */
    public void rollback() {
        requireTransaction("ROLLBACK");
        Map<String, ColumnIndex> rebuilt = new LinkedHashMap<>();
        for (IndexDefinition definition : snapshotDefinitions.values()) {
            Table table = load(snapshot.get(definition.tableName().toLowerCase()));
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
        reclaimPages();
    }

    /** The committed records, oldest first. */
    public List<CommitRecord> log() { requireOpen(); return List.copyOf(log); }

    /** Replays one logged change. The caller rebuilds the trees once all of them are in. */
    private void apply(RecoveryManager.Entry entry) {
        for (Map.Entry<String, Table> table : entry.tables().entrySet()) {
            tables.put(table.getKey(), store(table.getValue()));
        }
        definitions.clear();
        for (IndexDefinition definition : entry.indexes()) {
            definitions.put(definition.name().toLowerCase(), definition);
        }
        if (entry.transactionId() != RecoveryManager.NO_TRANSACTION) {
            log.add(new CommitRecord(entry.transactionId(), entry.changes()));
            transactionId = entry.transactionId();
        }
    }

    /** Logs a change made outside a transaction, which commits by itself. A transaction logs at COMMIT instead. */
    private void logSingleChange(Map<String, Table> changed, Map<String, IndexDefinition> indexes) {
        if (recovery == null || snapshot != null) return;
        append(new RecoveryManager.Entry(RecoveryManager.NO_TRANSACTION, List.of(), changed, indexes.values()));
    }

    /** Writes one entry to the recovery log, reporting a failed write as unchecked like other statement errors. */
    private void append(RecoveryManager.Entry entry) {
        try {
            recovery.append(entry);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write the recovery log: " + e.getMessage(), e);
        }
    }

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
        requireOpen();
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
        requireOpen();
        if (snapshot == null) throw new IllegalArgumentException(command + " requires an open transaction");
    }

    private StoredTable store(Table table) {
        if (storage == null) return new StoredTable(table, null);
        try { return new StoredTable(null, storage.write(table)); }
        catch (IOException e) { throw new UncheckedIOException("Unable to write table pages", e); }
    }

    private Table load(StoredTable table) {
        if (storage == null) return table.memory();
        try { return storage.read(table.pages()); }
        catch (IOException e) { throw new UncheckedIOException("Unable to read table pages", e); }
    }

    private void reclaimPages() {
        if (storage == null) return;
        List<TablePages.Reference> retained = new ArrayList<>();
        tables.values().forEach(table -> retained.add(table.pages()));
        if (snapshot != null) snapshot.values().forEach(table -> retained.add(table.pages()));
        storage.retain(retained);
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Database is closed");
    }

    @Override public void close() throws IOException {
        if (closed) return;
        if (storage != null) storage.close();
        if (temporaryFile != null) Files.deleteIfExists(temporaryFile);
        tables.clear();
        trees.clear();
        definitions.clear();
        snapshot = null;
        snapshotDefinitions = null;
        closed = true;
    }
}
