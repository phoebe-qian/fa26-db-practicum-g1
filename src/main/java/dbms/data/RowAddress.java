package dbms.data;

/**
 * Where an indexed row is stored: its heap page id and its slot number on that page.
 * An in-memory table has no pages. There the page is {@link #NO_PAGE} and the slot is the row number.
 */
public record RowAddress(long page, int slot) {
    public static final long NO_PAGE = -1L;
}
