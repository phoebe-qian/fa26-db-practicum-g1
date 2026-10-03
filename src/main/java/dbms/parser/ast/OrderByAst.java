package dbms.parser.ast;

public record OrderByAst(ExpressionAst expression, boolean ascending) { }