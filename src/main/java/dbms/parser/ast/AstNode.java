package dbms.parser.ast;

public sealed interface AstNode permits SelectAst, InsertAst, UpdateAst, DeleteAst, ExplainAst, CreateTableAst,
        CreateIndexAst, DropIndexAst, TransactionAst { }
