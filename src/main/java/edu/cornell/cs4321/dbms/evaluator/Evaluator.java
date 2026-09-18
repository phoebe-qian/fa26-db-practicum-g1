package edu.cornell.cs4321.dbms.evaluator;

import edu.cornell.cs4321.dbms.data.Database;
import edu.cornell.cs4321.dbms.data.Table;
import edu.cornell.cs4321.dbms.planner.plan.Plan;

public interface Evaluator {
    Table evaluate(Plan plan, Database database);
}
