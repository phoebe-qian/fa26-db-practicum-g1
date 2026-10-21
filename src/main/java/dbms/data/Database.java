package dbms.data;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Database {
    private final Map<String, Table> tables = new LinkedHashMap<>();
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
}
