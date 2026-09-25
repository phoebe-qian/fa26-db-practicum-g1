package dbms.planner.plan;

import dbms.parser.ast.ExpressionAst;

public record FilterPlan(Plan input, ExpressionAst predicate) implements Plan { }
