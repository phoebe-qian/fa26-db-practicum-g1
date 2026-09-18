package edu.cornell.cs4321.dbms.planner.plan;

public sealed interface Plan permits ScanPlan, FilterPlan, ProjectPlan { }
