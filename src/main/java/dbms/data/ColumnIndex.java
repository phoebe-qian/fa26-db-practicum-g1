package dbms.data;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Ordered in-memory index from one column's values to the {@linkplain RowAddress addresses} of the rows holding them.
 * It orders keys the way WHERE compares them, so 30 and 30.0 are the same key. NULLs are not indexed.
 * Mixed types or a non-finite number such as NaN cannot be indexed.
 */
public final class ColumnIndex {
    private final TreeMap<Object, List<RowAddress>> addresses = new TreeMap<>(Values::compare);
    /** The row number of slot 0 on each page the build visited. In memory, page NO_PAGE starts at row 0. */
    private final Map<Long, Integer> firstRows = new HashMap<>();
    private final String column;
    private final boolean unique;
    private Class<?> kind; // Number or String; null when the column has no non-null values
    private int rows;

    ColumnIndex(String column, boolean unique) {
        this.column = column;
        this.unique = unique;
    }

    /** Adds the next row in table order. A NULL is counted but not indexed. */
    void add(Object value, RowAddress address) {
        firstRows.putIfAbsent(address.page(), rows - address.slot());
        rows++;
        if (NullValue.isNull(value)) return;
        Class<?> valueKind = kindOf(value);
        if (valueKind == null) {
            throw new IllegalArgumentException("Column \"" + column + "\" contains a non-finite number");
        }
        if (kind != null && kind != valueKind) {
            throw new IllegalArgumentException("Column \"" + column + "\" contains mixed types");
        }
        kind = valueKind;
        List<RowAddress> rowsForKey = addresses.computeIfAbsent(value, key -> new ArrayList<>());
        rowsForKey.add(address);
        if (unique && rowsForKey.size() > 1) {
            throw new IllegalArgumentException("Column \"" + column + "\" contains duplicate values");
        }
    }

    /** True when looking up this literal returns exactly the rows that {@code column = literal} would keep. */
    public boolean supports(Object literal) {
        Class<?> literalKind = kindOf(literal);
        return literalKind != null && (kind == null || kind == literalKind);
    }

    /** Addresses of the rows with a value between the bounds, in table order. A null bound is open. */
    public List<RowAddress> range(Object low, boolean lowInclusive, Object high, boolean highInclusive) {
        if (low != null && high != null && Values.compare(low, high) > 0) return List.of();
        NavigableMap<Object, List<RowAddress>> keys = addresses;
        if (low != null && high != null) keys = addresses.subMap(low, lowInclusive, high, highInclusive);
        else if (low != null) keys = addresses.tailMap(low, lowInclusive);
        else if (high != null) keys = addresses.headMap(high, highInclusive);
        List<RowAddress> found = new ArrayList<>();
        keys.values().forEach(found::addAll);
        found.sort(Comparator.comparingInt(this::rowNumber));
        return found;
    }

    /** Addresses in join-key order. The addresses of one key stay in table order. */
    public List<RowAddress> addressesInKeyOrder() {
        List<RowAddress> found = new ArrayList<>();
        addresses.values().forEach(found::addAll);
        return found;
    }

    /** The position in table order of the row at an address this index holds. */
    public int rowNumber(RowAddress address) { return firstRows.get(address.page()) + address.slot(); }

    public int distinctValues() { return addresses.size(); }

    private static Class<?> kindOf(Object value) {
        if (value instanceof Number number) return Double.isFinite(number.doubleValue()) ? Number.class : null;
        if (value instanceof String) return String.class;
        return null;
    }
}
