package dbms.planner.plan;

import java.util.List;

/** One priced join strategy. {@code chosen} is the plan that runs. {@code steps} are its EXPLAIN lines. */
public record JoinCandidate(String label, double cost, boolean chosen, List<JoinStep> steps) {
    public JoinCandidate {
        steps = List.copyOf(steps);
    }
}
