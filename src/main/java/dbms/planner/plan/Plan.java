package dbms.planner.plan;

public sealed interface Plan permits ScanPlan, FilterPlan, ProjectPlan, DistinctPlan, Sort Plan, 
	InsertPlan, UpdatePlan, DeletePlan { }
