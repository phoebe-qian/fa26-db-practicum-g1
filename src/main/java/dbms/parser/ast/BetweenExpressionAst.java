package dbms.parser.ast;

public record BetweenExpressionAst(ExpressionAst value, ExpressionAst low,
                                   ExpressionAst high) implements ExpressionAst { }
