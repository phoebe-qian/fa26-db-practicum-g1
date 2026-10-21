package dbms.data;

/** When a {@link Database} builds the index for a column. */
public enum IndexMode {
    /** Build a column's index on its first lookup and keep it until the table is replaced. */
    LAZY,
    /** Build every column's index when the table is added. */
    ALL,
    /** Never index; the planner falls back to scanning. */
    NONE;

    /** Parses {@code --index lazy|all|none}. */
    public static IndexMode fromFlag(String value) {
        return switch (value.toLowerCase()) {
            case "lazy" -> LAZY;
            case "all" -> ALL;
            case "none" -> NONE;
            default -> throw new IllegalArgumentException(
                    "Usage: java ... Main --csv <path> [--gui] [--index lazy|all|none]");
        };
    }
}
