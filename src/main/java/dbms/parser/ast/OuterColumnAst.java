package dbms.parser.ast;

/** A column resolved by the planner in an enclosing query scope. */
public record OuterColumnAst(int depth, int index) implements ExpressionAst { }
