package dbms.parser.ast;

public record BooleanExpressionAst(ExpressionAst left, BooleanOperator operator,
                                   ExpressionAst right) implements ExpressionAst { }
