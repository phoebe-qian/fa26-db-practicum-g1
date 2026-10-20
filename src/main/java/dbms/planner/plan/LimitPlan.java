package dbms.planner.plan;

/** Keeps the first {@code count} rows of {@code input}. */
public record LimitPlan(Plan input, long count) implements Plan { }
