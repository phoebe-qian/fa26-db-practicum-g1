package dbms.storage;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class FilePageStoreIoTest {
    private static final class MemoryFile implements FilePageStore.FileAccess {
        private byte[] bytes = new byte[0];
        private int maxTransfer = Integer.MAX_VALUE;
        private boolean noProgressRead;
        private boolean unexpectedEof;
        private boolean noProgressWrite;
        private int writesBeforeFailure = -1;
        private boolean closed;

        @Override public long size() throws IOException {
            requireOpen();
            return bytes.length;
        }

        @Override public int read(ByteBuffer target, long position) throws IOException {
            requireOpen();
            if (noProgressRead) return 0;
            if (unexpectedEof || position >= bytes.length) return -1;

            int count = Math.min(
                    Math.min(target.remaining(), maxTransfer),
                    bytes.length - (int) position
            );

            target.put(bytes, (int) position, count);
            return count;
        }

        @Override public int write(ByteBuffer source, long position) throws IOException {
            requireOpen();
            if (noProgressWrite) return 0;
            if (writesBeforeFailure == 0) {
                throw new IOException("Simulated write failure");
            }

            int count = Math.min(source.remaining(), maxTransfer);
            int end = Math.toIntExact(position) + count;

            if (end > bytes.length) {
                bytes = Arrays.copyOf(bytes, end);
            }

            source.get(bytes, Math.toIntExact(position), count);

            if (writesBeforeFailure > 0) writesBeforeFailure--;
            return count;
        }

        @Override public void truncate(long size) throws IOException {
            requireOpen();
            bytes = Arrays.copyOf(bytes, Math.toIntExact(size));
        }

        @Override public void force() throws IOException {
            requireOpen();
        }

        @Override public void close() {
            closed = true;
        }

        private void requireOpen() throws IOException {
            if (closed) throw new IOException("File is closed");
        }
    }

    @Test void completesPartialPageReadsAndWrites() throws IOException {
        MemoryFile file = new MemoryFile();
        file.maxTransfer = 37;

        try (var store = new FilePageStore(file)) {
            long page = store.allocatePage();
            byte[] expected = new byte[PageStore.PAGE_SIZE];

            for (int i = PageHeader.SIZE; i < expected.length; i++) {
                expected[i] = (byte) i;
            }
            PageHeader.stamp(expected);

            store.writePage(page, expected);
            assertArrayEquals(expected, store.readPage(page));
        }
    }

    @Test void zeroProgressReadFailsInsteadOfLooping() throws IOException {
        MemoryFile file = new MemoryFile();

        try (var store = new FilePageStore(file)) {
            store.allocatePage();
            file.noProgressRead = true;

            assertThrows(IOException.class, () -> store.readPage(0));
        }
    }

    @Test void unexpectedEofFailsInsteadOfReturningAnIncompletePage() throws IOException {
        MemoryFile file = new MemoryFile();

        try (var store = new FilePageStore(file)) {
            store.allocatePage();
            file.unexpectedEof = true;

            assertThrows(IOException.class, () -> store.readPage(0));
        }
    }

    @Test void zeroProgressWriteFailsAndAllocationIsRolledBack() throws IOException {
        MemoryFile file = new MemoryFile();

        try (var store = new FilePageStore(file)) {
            file.noProgressWrite = true;

            assertThrows(IOException.class, store::allocatePage);
            assertEquals(0, file.size());
        }
    }

    @Test void zeroProgressPageWriteFails() throws IOException {
        MemoryFile file = new MemoryFile();

        try (var store = new FilePageStore(file)) {
            store.allocatePage();
            file.noProgressWrite = true;

            byte[] page = new byte[PageStore.PAGE_SIZE];
            PageHeader.stamp(page);
            assertThrows(IOException.class, () -> store.writePage(0, page));
        }
    }

    @Test void partialAllocationIsRolledBackWhenLaterWriteFails() throws IOException {
        MemoryFile file = new MemoryFile();

        try (var store = new FilePageStore(file)) {
            store.allocatePage();
            long originalSize = file.size();

            file.maxTransfer = 100;
            file.writesBeforeFailure = 1;

            assertThrows(IOException.class, store::allocatePage);

            assertEquals(originalSize, file.size());
            byte[] blank = new byte[PageStore.PAGE_SIZE];
            PageHeader.stamp(blank);
            assertArrayEquals(blank, store.readPage(0));
        }
    }
}