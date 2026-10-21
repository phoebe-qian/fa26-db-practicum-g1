package dbms.planner.plan;

/** One priced join strategy. {@code chosen} is the plan that runs. */
public record JoinCandidate(String label, double cost, boolean chosen) { }
