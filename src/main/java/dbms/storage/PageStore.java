package dbms.storage;

import java.io.IOException;

/** Fixed-size pages in one store. Page numbers are local to this store and start at zero. */
public interface PageStore extends AutoCloseable {
    int PAGE_SIZE = 4096;

    /** Appends a page with a zero payload and a matching header, and returns its number. */
    long allocatePage() throws IOException;

    /** Returns a fresh array containing exactly one existing page. A header mismatch is an error. */
    byte[] readPage(long pageNumber) throws IOException;

    /** Replaces one existing page. The array is PAGE_SIZE bytes and its header must match the payload. */
    void writePage(long pageNumber, byte[] data) throws IOException;

    /** Forces completed writes to storage. This is not a transaction commit. */
    void sync() throws IOException;

    @Override void close() throws IOException;
}
