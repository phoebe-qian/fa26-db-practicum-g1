package dbms.storage;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** Single-threaded page file. One owner must control writes and allocation for a file. */
public final class FilePageStore implements PageStore {
    private final FileChannel file;

    public FilePageStore(Path path) throws IOException {
        file = FileChannel.open(path, CREATE, READ, WRITE);
        if (file.size() % PAGE_SIZE != 0) {
            file.close();
            throw new IOException("Page file length must be a multiple of " + PAGE_SIZE);
        }
    }

    @Override public long allocatePage() throws IOException {
        long pageNumber = file.size() / PAGE_SIZE;
        writeAt(pageNumber, new byte[PAGE_SIZE]);
        return pageNumber;
    }

    @Override public byte[] readPage(long pageNumber) throws IOException {
        requirePage(pageNumber);
        ByteBuffer buffer = ByteBuffer.allocate(PAGE_SIZE);
        long offset = pageNumber * PAGE_SIZE;
        while (buffer.hasRemaining()) {
            int count = file.read(buffer, offset + buffer.position());
            if (count < 0) throw new EOFException("Incomplete page " + pageNumber);
        }
        return buffer.array();
    }

    @Override public void writePage(long pageNumber, byte[] data) throws IOException {
        if (data.length != PAGE_SIZE) throw new IllegalArgumentException("Expected exactly " + PAGE_SIZE + " bytes");
        requirePage(pageNumber);
        writeAt(pageNumber, data);
    }

    private void writeAt(long pageNumber, byte[] data) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(data);
        long offset = pageNumber * PAGE_SIZE;
        while (buffer.hasRemaining()) file.write(buffer, offset + buffer.position());
    }

    private void requirePage(long pageNumber) throws IOException {
        if (pageNumber < 0 || pageNumber >= file.size() / PAGE_SIZE) {
            throw new IllegalArgumentException("Unknown page: " + pageNumber);
        }
    }

    @Override public void sync() throws IOException { file.force(true); }

    @Override public void close() throws IOException { file.close(); }
}
