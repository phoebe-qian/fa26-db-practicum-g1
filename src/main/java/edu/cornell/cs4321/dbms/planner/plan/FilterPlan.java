package edu.cornell.cs4321.dbms.planner.plan;

import edu.cornell.cs4321.dbms.parser.ast.ExpressionAst;

public record FilterPlan(Plan input, ExpressionAst predicate) implements Plan { }
