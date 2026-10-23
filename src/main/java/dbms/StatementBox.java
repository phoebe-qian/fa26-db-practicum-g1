package dbms;

/** Splits the window's statement box on semicolons, leaving the unrun tail as typed. */
public final class StatementBox {
    private StatementBox() {}

    /** The next statement, and the text that should stay in the box after it is removed. */
    public record Cut(String statement, String rest) {}

    public static Cut cutFirst(String sql) {
        int start = 0;
        while (start < sql.length() && Character.isWhitespace(sql.charAt(start))) start++;
        if (start == sql.length()) return new Cut("", "");
        int semi = sql.indexOf(';', start);
        String statement = (semi < 0 ? sql.substring(start) : sql.substring(start, semi)).trim();
        if (statement.isEmpty()) return semi < 0 ? new Cut("", "") : cutFirst(sql.substring(semi + 1));
        if (semi < 0) return new Cut(statement, "");
        String rest = sql.substring(semi + 1);
        if (rest.startsWith("\r\n")) rest = rest.substring(2);
        else if (!rest.isEmpty() && (rest.charAt(0) == '\n' || rest.charAt(0) == '\r')) rest = rest.substring(1);
        return new Cut(statement, rest);
    }
}
