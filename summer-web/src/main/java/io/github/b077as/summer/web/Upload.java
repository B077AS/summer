package io.github.b077as.summer.web;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * One file of a {@code multipart/form-data} body. It is in memory when the body fits into {@code server.max-body-bytes}; a
 * larger one, which a route takes with {@link MaxBody}, is in a temporary file. That is deleted when the route returns:
 * {@link #saveTo} keeps it.
 */
public final class Upload {
    private final String name;
    private final String filename;
    private final String contentType;
    private final long size;
    private final byte[] bytes;          // or
    private final Spool.File file;

    Upload(String name, String filename, String contentType, byte[] bytes) { this(name, filename, contentType, bytes.length, bytes, null); }

    Upload(String name, String filename, String contentType, Spool.File file) { this(name, filename, contentType, file.size(), null, file); }

    private Upload(String name, String filename, String contentType, long size, byte[] bytes, Spool.File file) {
        this.name = name;
        this.filename = filename;
        this.contentType = contentType;
        this.size = size;
        this.bytes = bytes;
        this.file = file;
    }

    /** The form field. */
    public String name() { return name; }

    /** The client's file name without any directory. It is still client input: never build a path from it. */
    public String filename() { return filename; }

    /** What the client claims the content is. */
    public String contentType() { return contentType; }

    public long size() { return size; }

    /** The content, all of it in memory. For a large file use {@link #stream} or {@link #saveTo}. */
    public byte[] bytes() {
        if (bytes != null) return bytes;
        try {
            return Files.readAllBytes(file.path());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The content, piece by piece. Close it. */
    public InputStream stream() throws IOException { return bytes != null ? new ByteArrayInputStream(bytes) : Files.newInputStream(file.path()); }

    /**
     * Writes the content to a new file. One that was too large for the memory is only moved there, which takes no time when
     * {@code web.upload.dir} is on the same disk.
     *
     * @throws java.nio.file.FileAlreadyExistsException if there is a file already; it is not touched
     */
    public void saveTo(Path target) throws IOException {
        if (file != null) file.keep(target);
        else Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }
}
