package dbms.planner.plan;

public sealed interface Plan permits ScanPlan, FilterPlan, ProjectPlan, DistinctPlan,
	InsertPlan, UpdatePlan, DeletePlan { }
