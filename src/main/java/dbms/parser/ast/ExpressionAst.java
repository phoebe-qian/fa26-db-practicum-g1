package dbms.parser.ast;

public sealed interface ExpressionAst permits ColumnAst, LiteralAst, AggregateAst, BinaryExpressionAst,
        BooleanExpressionAst, NotExpressionAst, BetweenExpressionAst { }