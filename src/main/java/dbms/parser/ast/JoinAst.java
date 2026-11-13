package dbms.parser.ast;

public record JoinAst(String tableName, ExpressionAst condition, JoinType joinType) { }
