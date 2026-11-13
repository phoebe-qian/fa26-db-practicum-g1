package dbms.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;

/** The header at the front of every page: a magic value and a checksum of the payload. */
public final class PageHeader {
    /** Bytes reserved at the front of a page. The payload is {@code PAGE_SIZE} minus this. */
    public static final int SIZE = 8;

    private static final int MAGIC = 0x50474831;

    private PageHeader() {}

    /** Writes the magic and the checksum of the payload already stored after the header. */
    public static void stamp(byte[] page) {
        requirePage(page);
        ByteBuffer.wrap(page).putInt(MAGIC).putInt(checksum(page));
    }

    /** Rejects a page whose magic or checksum does not match its payload. */
    public static void verify(byte[] page) throws IOException {
        requirePage(page);
        ByteBuffer header = ByteBuffer.wrap(page);
        if (header.getInt() != MAGIC || header.getInt() != checksum(page)) {
            throw new IOException("Page checksum mismatch");
        }
    }

    /** The CRC-32 of the payload. The header itself is not included. */
    private static int checksum(byte[] page) {
        CRC32 crc = new CRC32();
        crc.update(page, SIZE, page.length - SIZE);
        return (int) crc.getValue();
    }

    private static void requirePage(byte[] page) {
        if (page.length != PageStore.PAGE_SIZE) {
            throw new IllegalArgumentException("Expected exactly " + PageStore.PAGE_SIZE + " bytes");
        }
    }
}
