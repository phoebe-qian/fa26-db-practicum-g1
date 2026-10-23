package dbms.planner.plan;

/** How a two-table join reads its inputs. */
public enum JoinMethod {
    NESTED_LOOP,
    INDEX_NESTED_LOOP,
    MERGE,
    HASH
}
