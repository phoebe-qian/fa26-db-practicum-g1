package edu.cornell.cs4321.dbms.parser.ast;

public record BinaryExpressionAst(ExpressionAst left, BinaryOperator operator,
                                  ExpressionAst right) implements ExpressionAst { }
