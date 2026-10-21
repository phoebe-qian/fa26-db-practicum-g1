package dbms.planner.plan;

import dbms.data.Values;

/**
 * Reads only the rows of {@code tableName} whose {@code column} falls between {@code low} and {@code high},
 * using the column's index. A null bound is open; equal inclusive bounds are an equality lookup.
 */
public record IndexScanPlan(String tableName, String column, Object low, boolean lowInclusive,
                            Object high, boolean highInclusive) implements Plan {
    public static IndexScanPlan equal(String tableName, String column, Object value) {
        return new IndexScanPlan(tableName, column, value, true, value, true);
    }

    public boolean isEquality() {
        return low != null && high != null && lowInclusive && highInclusive && Values.compare(low, high) == 0;
    }
}
