package dbms.parser.ast;

public record ExplainAst(SelectAst query) implements AstNode { }
