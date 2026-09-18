package edu.cornell.cs4321.dbms.parser.ast;

public sealed interface ExpressionAst permits ColumnAst, LiteralAst, BinaryExpressionAst { }
