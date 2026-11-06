package dbms.parser.ast;

public enum JoinType { 
    INNER, LEFT, RIGHT, FULL; 

    /** True when unmatched rows of the written-left table survive. */
    public boolean preservesLeft() { return this == LEFT || this == FULL; }

    /** True when unmatched rows of the written-right table survive. */
    public boolean preservesRight() { return this == RIGHT || this == FULL; }
}
