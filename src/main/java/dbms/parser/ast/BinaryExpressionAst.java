package dbms.parser.ast;

public record BinaryExpressionAst(ExpressionAst left, BinaryOperator operator,
                                  ExpressionAst right) implements ExpressionAst { }
