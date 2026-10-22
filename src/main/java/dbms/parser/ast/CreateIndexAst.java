package dbms.parser.ast;

public record CreateIndexAst(String name, String tableName, String column, boolean unique) implements AstNode { }
