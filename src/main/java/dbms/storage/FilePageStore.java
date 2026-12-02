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
    interface FileAccess extends AutoCloseable {
        long size() throws IOException;
        int read(ByteBuffer buffer, long position) throws IOException;
        int write(ByteBuffer buffer, long position) throws IOException;
        void truncate(long size) throws IOException;
        void force() throws IOException;
        @Override void close() throws IOException;
    }

    private static final class ChannelAccess implements FileAccess {
        private final FileChannel channel;

        private ChannelAccess(Path path) throws IOException {
            channel = FileChannel.open(path, CREATE, READ, WRITE);
        }

        @Override public long size() throws IOException { return channel.size(); }

        @Override public int read(ByteBuffer buffer, long position) throws IOException {
            return channel.read(buffer, position);
        }

        @Override public int write(ByteBuffer buffer, long position) throws IOException {
            return channel.write(buffer, position);
        }

        @Override public void truncate(long size) throws IOException {
            channel.truncate(size);
        }

        @Override public void force() throws IOException {
            channel.force(true);
        }

        @Override public void close() throws IOException {
            channel.close();
        }
    }

    private final FileAccess file;

    public FilePageStore(Path path) throws IOException {
        this(new ChannelAccess(path));
    }

    FilePageStore(FileAccess file) throws IOException {
        this.file = file;
        if (file.size() % PAGE_SIZE != 0) {
            file.close();
            throw new IOException("Page file length must be a multiple of " + PAGE_SIZE);
        }
    }

    @Override public long allocatePage() throws IOException {
        long originalSize = file.size();
        long pageNumber = originalSize / PAGE_SIZE;
        try {
            byte[] blank = new byte[PAGE_SIZE];
            PageHeader.stamp(blank);
            writeAt(pageNumber, blank);
            return pageNumber;
        } catch (IOException failure) {
            try {
                file.truncate(originalSize);
            } catch (IOException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
    }

    @Override public byte[] readPage(long pageNumber) throws IOException {
        requirePage(pageNumber);
        ByteBuffer buffer = ByteBuffer.allocate(PAGE_SIZE);
        long offset = pageNumber * PAGE_SIZE;

        while (buffer.hasRemaining()) {
            int count = file.read(buffer, offset + buffer.position());
            if (count < 0) throw new EOFException("Incomplete page " + pageNumber);
            if (count == 0) throw new IOException("Page read made no progress: " + pageNumber);
        }

        byte[] data = buffer.array();
        PageHeader.verify(data);
        return data;
    }

    @Override public void writePage(long pageNumber, byte[] data) throws IOException {
        if (data.length != PAGE_SIZE) {
            throw new IllegalArgumentException("Expected exactly " + PAGE_SIZE + " bytes");
        }
        requirePage(pageNumber);
        PageHeader.verify(data);
        writeAt(pageNumber, data);
    }

    private void writeAt(long pageNumber, byte[] data) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(data);
        long offset = pageNumber * PAGE_SIZE;

        while (buffer.hasRemaining()) {
            int count = file.write(buffer, offset + buffer.position());
            if (count == 0) throw new IOException("Page write made no progress: " + pageNumber);
        }
    }

    private void requirePage(long pageNumber) throws IOException {
        if (pageNumber < 0 || pageNumber >= file.size() / PAGE_SIZE) {
            throw new IllegalArgumentException("Unknown page: " + pageNumber);
        }
    }

    /** The number of pages currently in the file. */
    public long pageCount() throws IOException {
        return file.size() / PAGE_SIZE;
    }

    @Override public void sync() throws IOException {
        file.force();
    }

    @Override public void close() throws IOException {
        file.close();
    }
}