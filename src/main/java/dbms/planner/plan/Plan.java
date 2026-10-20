package dbms.planner.plan;

public sealed interface Plan permits ScanPlan, FilterPlan, ProjectPlan, DistinctPlan, ExplainPlan, SortPlan, LimitPlan,
	InsertPlan, UpdatePlan, DeletePlan, CreateTablePlan, GroupByPlan, TransactionPlan { }
