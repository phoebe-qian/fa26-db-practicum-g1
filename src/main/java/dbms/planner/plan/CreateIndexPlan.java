package dbms.planner.plan;

public record CreateIndexPlan(String name, String tableName, String column, boolean unique) implements Plan { }
