package dbms.parser.ast;

public record IsNullAst(ExpressionAst operand, boolean negated) implements ExpressionAst { }
