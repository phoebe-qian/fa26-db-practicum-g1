package dbms.planner.plan;

public record ScanPlan(String tableName, String alias) implements Plan {
    public ScanPlan { alias = alias == null ? tableName : alias; }
    public ScanPlan(String tableName) { this(tableName, tableName); }
}