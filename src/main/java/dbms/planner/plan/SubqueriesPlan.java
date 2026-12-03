package dbms.planner.plan;

import dbms.parser.ast.SelectAst;
import java.util.Map;

/** Nested query plans, compiled before any rows are evaluated. */
public record SubqueriesPlan(Plan input, Map<SelectAst, Plan> queries) implements Plan {
    public SubqueriesPlan { queries = Map.copyOf(queries); }
}
