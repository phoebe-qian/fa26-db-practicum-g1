package dbms.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Ordered in-memory index from one column's values to the positions of the rows holding them.
 * It orders keys the way WHERE compares them, so 30 and 30.0 are the same key. NULLs are not indexed.
 * Mixed types or a non-finite number such as NaN cannot be indexed.
 */
public final class ColumnIndex {
    private final TreeMap<Object, List<Integer>> positions = new TreeMap<>(Values::compare);
    private Class<?> kind; // Number or String; null when the column has no non-null values

    ColumnIndex(Table table, int column, boolean unique) {
        String name = table.schema().get(column).name();
        for (int i = 0; i < table.rows().size(); i++) {
            Object value = table.rows().get(i).valueAt(column);
            if (NullValue.isNull(value)) continue;
            Class<?> valueKind = kindOf(value);
            if (valueKind == null) {
                throw new IllegalArgumentException("Column \"" + name + "\" contains a non-finite number");
            }
            if (kind != null && kind != valueKind) {
                throw new IllegalArgumentException("Column \"" + name + "\" contains mixed types");
            }
            kind = valueKind;
            List<Integer> rows = positions.computeIfAbsent(value, key -> new ArrayList<>());
            rows.add(i);
            if (unique && rows.size() > 1) {
                throw new IllegalArgumentException("Column \"" + name + "\" contains duplicate values");
            }
        }
    }

    /** True when looking up this literal returns exactly the rows that {@code column = literal} would keep. */
    public boolean supports(Object literal) {
        Class<?> literalKind = kindOf(literal);
        return literalKind != null && (kind == null || kind == literalKind);
    }

    /** Positions of the rows with a value between the bounds, in table order. A null bound is open. */
    public List<Integer> range(Object low, boolean lowInclusive, Object high, boolean highInclusive) {
        if (low != null && high != null && Values.compare(low, high) > 0) return List.of();
        NavigableMap<Object, List<Integer>> keys = positions;
        if (low != null && high != null) keys = positions.subMap(low, lowInclusive, high, highInclusive);
        else if (low != null) keys = positions.tailMap(low, lowInclusive);
        else if (high != null) keys = positions.headMap(high, highInclusive);
        List<Integer> rows = new ArrayList<>();
        keys.values().forEach(rows::addAll);
        Collections.sort(rows);
        return rows;
    }

    /** Positions in join-key order. The positions of one key stay in table order. */
    public List<Integer> positionsInKeyOrder() {
        List<Integer> rows = new ArrayList<>();
        positions.values().forEach(rows::addAll);
        return rows;
    }

    public int distinctValues() { return positions.size(); }

    private static Class<?> kindOf(Object value) {
        if (value instanceof Number number) return Double.isFinite(number.doubleValue()) ? Number.class : null;
        if (value instanceof String) return String.class;
        return null;
    }
}
