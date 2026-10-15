package dbms.planner.plan;

public sealed interface Plan permits ScanPlan, FilterPlan, ProjectPlan, DistinctPlan, ExplainPlan, SortPlan, 
	InsertPlan, UpdatePlan, DeletePlan, CreateTablePlan { }
