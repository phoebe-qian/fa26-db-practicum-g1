package dbms.parser.ast;

/** A WHERE subquery; a null operand denotes EXISTS. */
public record SubqueryAst(ExpressionAst operand, SelectAst query, boolean negated) implements ExpressionAst { }
