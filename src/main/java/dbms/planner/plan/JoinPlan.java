package dbms.planner.plan;

import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.JoinType;

import java.util.List;

/**
 * Joins {@code left} then {@code right} in written FROM order.
 * {@code readLeftFirst} is which input is read first: the nested-loop outer, the index-loop outer,
 * or the hash build. Result columns stay in written order either way.
 */
public record JoinPlan(Plan left, Plan right, ExpressionAst condition, JoinType type, JoinMethod method,
                       boolean readLeftFirst, List<JoinCandidate> candidates) implements Plan {
    public JoinPlan {
        candidates = List.copyOf(candidates);
    }

    /** Nested loop that reads the FROM table first. */
    public JoinPlan(Plan left, Plan right, ExpressionAst condition, JoinType type) {
        this(left, right, condition, type, JoinMethod.NESTED_LOOP, true, List.of());
    }
}
