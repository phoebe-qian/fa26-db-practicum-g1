package dbms.data;

/**
 * Represents a SQL NULL (missing value).
 * We can't store a real Java null in Row because List.copyOf() rejects nulls,
 * so this single shared constant stands in for it.
 */
public enum NullValue {
    INSTANCE;

    public static boolean isNull(Object value) {
        return value == INSTANCE;
    }

    @Override public String toString() { return "NULL"; }
}
