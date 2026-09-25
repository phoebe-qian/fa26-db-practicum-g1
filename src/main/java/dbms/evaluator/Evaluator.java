package dbms.evaluator;

import dbms.data.Database;
import dbms.data.Table;
import dbms.planner.plan.Plan;

public interface Evaluator {
    Table evaluate(Plan plan, Database database);
}
