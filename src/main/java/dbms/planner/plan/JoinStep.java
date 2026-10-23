package dbms.planner.plan;

/** One pass of a join step. {@code unit} is the cost of one pass. {@code times} is how often it runs. */
public record JoinStep(String text, double unit, double times) {}
