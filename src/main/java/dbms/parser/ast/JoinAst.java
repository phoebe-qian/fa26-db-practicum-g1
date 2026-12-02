package dbms.parser.ast;

import java.util.Optional;

public record JoinAst(String tableName, ExpressionAst condition, JoinType joinType, Optional<String> alias) {
    public JoinAst { alias = alias == null ? Optional.empty() : alias; }
}