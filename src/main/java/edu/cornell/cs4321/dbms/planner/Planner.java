package edu.cornell.cs4321.dbms.planner;

import edu.cornell.cs4321.dbms.parser.ast.AstNode;
import edu.cornell.cs4321.dbms.planner.plan.Plan;

public interface Planner {
    Plan plan(AstNode ast);
}
