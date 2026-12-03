package dbms.planner.plan;

public sealed interface Plan permits ScanPlan, IndexScanPlan, FilterPlan, ProjectPlan, DistinctPlan, ExplainPlan, SortPlan, LimitPlan,
	InsertPlan, UpdatePlan, DeletePlan, CreateTablePlan, CreateIndexPlan, DropIndexPlan, JoinPlan, GroupByPlan, TransactionPlan, SubqueriesPlan { }
