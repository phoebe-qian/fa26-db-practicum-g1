package dbms.parser.ast;

public sealed interface ExpressionAst permits ColumnAst, LiteralAst, AggregateAst, BinaryExpressionAst, IsNullAst,
        BooleanExpressionAst, NotExpressionAst, BetweenExpressionAst, AliasAst, SubqueryAst, OuterColumnAst { }
