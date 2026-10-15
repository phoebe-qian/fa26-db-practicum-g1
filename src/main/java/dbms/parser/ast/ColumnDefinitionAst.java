package dbms.parser.ast;

import dbms.data.ColumnType;

public record ColumnDefinitionAst(String name, ColumnType type) { }
