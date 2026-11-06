package dbms;

import dbms.storage.FilePageStore;
import dbms.storage.PageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FilePageStoreTest {
    @TempDir Path directory;

    @Test void allocatesZeroPagesAndKeepsWritesAcrossReopen() throws IOException {
        Path path = directory.resolve("pages.db");
        byte[] data = new byte[PageStore.PAGE_SIZE];
        data[0] = 42;
        data[data.length - 1] = 99;
        try (var store = new FilePageStore(path)) {
            assertEquals(0, store.allocatePage());
            assertEquals(1, store.allocatePage());
            assertArrayEquals(new byte[PageStore.PAGE_SIZE], store.readPage(0));
            store.writePage(1, data);
            store.sync();
        }
        try (var store = new FilePageStore(path)) {
            assertArrayEquals(data, store.readPage(1));
            assertArrayEquals(new byte[PageStore.PAGE_SIZE], store.readPage(0));
            assertEquals(2, store.allocatePage());
        }
        assertEquals(3L * PageStore.PAGE_SIZE, Files.size(path));
    }

    @Test void validatesPageNumbersAndWriteSizesWithoutExtendingFile() throws IOException {
        Path path = directory.resolve("pages.db");
        try (var store = new FilePageStore(path)) {
            assertThrows(IllegalArgumentException.class, () -> store.readPage(0));
            store.allocatePage();
            assertThrows(IllegalArgumentException.class, () -> store.readPage(-1));
            assertThrows(IllegalArgumentException.class, () -> store.readPage(Long.MAX_VALUE));
            assertThrows(IllegalArgumentException.class, () -> store.writePage(0, new byte[1]));
            assertThrows(IllegalArgumentException.class,
                    () -> store.writePage(1, new byte[PageStore.PAGE_SIZE]));
        }
        assertEquals(PageStore.PAGE_SIZE, Files.size(path));
    }

    @Test void rejectsTruncatedFileWithoutChangingIt() throws IOException {
        Path path = directory.resolve("broken.db");
        Files.write(path, new byte[] {1, 2, 3});
        assertThrows(IOException.class, () -> new FilePageStore(path));
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(path));
    }

    @Test void doesNotReturnAPageAfterTheBackingFileIsTruncated() throws IOException {
        Path path = directory.resolve("pages.db");

        try (var store = new FilePageStore(path)) {
            store.allocatePage();

            try (var channel = java.nio.channels.FileChannel.open(
                    path, java.nio.file.StandardOpenOption.WRITE)) {
                channel.truncate(PageStore.PAGE_SIZE - 1);
            }

            assertThrows(IllegalArgumentException.class, () -> store.readPage(0));
        }
    }
}
