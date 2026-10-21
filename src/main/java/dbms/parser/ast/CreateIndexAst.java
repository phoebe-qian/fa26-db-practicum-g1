package dbms.parser.ast;

public record CreateIndexAst(String name, String tableName, String column) implements AstNode { }
