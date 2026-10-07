package dbms.parser.ast;

public sealed interface ExpressionAst permits ColumnAst, LiteralAst, BinaryExpressionAst, IsNullAst, 
        BooleanExpressionAst, NotExpressionAst, BetweenExpressionAst { }
