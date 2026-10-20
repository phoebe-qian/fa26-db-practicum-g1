package dbms.parser.ast;

/** A BEGIN, COMMIT, or ROLLBACK statement. */
public record TransactionAst(TransactionCommand command) implements AstNode { }
