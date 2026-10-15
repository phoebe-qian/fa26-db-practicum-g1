package dbms.parser.ast;

public record AssignmentAst(String columnName, ExpressionAst value) { }