package dbms.planner.plan;

import dbms.parser.ast.ExpressionAst;

public record JoinPlan(Plan left, Plan right, ExpressionAst condition) implements Plan { }