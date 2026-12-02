package dbms.parser.ast;

public record AliasAst(ExpressionAst expression, String alias) implements ExpressionAst { }