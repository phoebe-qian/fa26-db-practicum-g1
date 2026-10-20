package dbms.planner.plan;

import dbms.parser.ast.TransactionCommand;

/** Opens, commits, or rolls back the transaction on the database. */
public record TransactionPlan(TransactionCommand command) implements Plan { }
