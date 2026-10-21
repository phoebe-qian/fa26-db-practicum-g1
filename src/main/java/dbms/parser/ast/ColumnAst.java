package dbms.parser.ast;

public record ColumnAst(String table, String name) implements ExpressionAst {
    public ColumnAst(String name) { this(null, name); }   // existing callers still compile
    @Override public String toString() {
        return table == null ? "ColumnAst[name=" + name + "]"
                : "ColumnAst[table=" + table + ", name=" + name + "]";
    }
}