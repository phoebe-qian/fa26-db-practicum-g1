package dbms.data;

import java.math.BigDecimal;

public final class Values {
    private Values() {}

    /** Orders two non-null values the way WHERE compares them: numbers by value, then text, then booleans. */
    public static int compare(Object left, Object right) {
        if (left instanceof Number l && right instanceof Number r) {
            return new BigDecimal(l.toString()).compareTo(new BigDecimal(r.toString()));
        }
        if (left instanceof String l && right instanceof String r) return l.compareTo(r);
        if (left instanceof Boolean l && right instanceof Boolean r) return l.compareTo(r);
        throw new IllegalArgumentException("Cannot compare values: " + left + " and " + right);
    }
}
