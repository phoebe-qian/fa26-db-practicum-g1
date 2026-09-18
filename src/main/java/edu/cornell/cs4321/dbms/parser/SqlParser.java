package edu.cornell.cs4321.dbms.parser;

import edu.cornell.cs4321.dbms.parser.ast.AstNode;

public interface SqlParser {
    AstNode parse(String sql);
}
