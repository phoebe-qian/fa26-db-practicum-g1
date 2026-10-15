package dbms.planner;

import dbms.data.Database;
import dbms.parser.ast.AstNode;
import dbms.planner.plan.Plan;

public interface Planner {
    Plan plan(AstNode ast, Database database);
}
