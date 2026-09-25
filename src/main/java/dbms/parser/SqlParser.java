package dbms.parser;

import dbms.parser.ast.AstNode;

public interface SqlParser {
    AstNode parse(String sql);
}
