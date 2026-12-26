package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Status;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** The files of one request while it is handled. Only the application's user can read them, and they go when it ends. */
final class Spool {
    private static final System.Logger LOG = System.getLogger(Spool.class.getName());

    /** Where they are, and what those of all requests may take together. */
    static final class Disk {
        private final Path directory;
        private final AtomicLong used = new AtomicLong();
        private volatile long max;

        Disk(Path directory, long max) {
            this.directory = directory;
            this.max = max;
        }

        /** Whatever the setting, one body of the largest size has to fit. */
        void fits(long bytes) { max = Math.max(max, bytes); }

        long used() { return used.get(); }

        private void take(long bytes) {
            if (used.addAndGet(bytes) <= max) return;
            used.addAndGet(-bytes);
            throw new HttpError(Status.SERVICE_UNAVAILABLE, "too many uploads at the moment");
        }
    }

    private final Disk disk;
    private final List<File> files = new ArrayList<>(1);

    Spool(Disk disk) { this.disk = disk; }

    File open() throws IOException {
        Path path = disk.directory == null ? Files.createTempFile("summer-upload-", ".tmp")
                : Files.createTempFile(disk.directory, "summer-upload-", ".tmp");
        File file = new File(path);
        files.add(file);               // before anything else can fail
        file.out = Files.newOutputStream(path);
        return file;
    }

    void delete() {
        for (File file : files) file.delete();
        files.clear();
    }

    final class File implements AutoCloseable {
        private OutputStream out;
        private Path path;
        private boolean kept;
        private long size;

        private File(Path path) { this.path = path; }

        void write(byte[] bytes, int from, int length) throws IOException {
            disk.take(length);
            size += length;
            out.write(bytes, from, length);
        }

        long size() { return size; }

        Path path() { return path; }

        @Override public void close() throws IOException { out.close(); }

        /**
         * Moves it, which takes no time within one file system. The target is made first: that fails if there is one already,
         * and says which permissions a new file has here, as the temporary one is for this user alone.
         */
        void keep(Path target) throws IOException {
            if (kept) {
                Files.copy(path, target);
                return;
            }
            Files.createFile(target);
            boolean moved = false;
            try {
                var permissions = Files.getFileStore(target).supportsFileAttributeView("posix") ? Files.getPosixFilePermissions(target) : null;
                Files.move(path, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                if (permissions != null) Files.setPosixFilePermissions(target, permissions);
                moved = true;
            } finally {
                if (!moved) Files.deleteIfExists(target);
            }
            path = target;
            kept = true;
        }

        private void delete() {
            disk.used.addAndGet(-size);
            size = 0;
            try {
                if (out != null) out.close();
                if (!kept) Files.delete(path);
            } catch (NoSuchFileException gone) {
                // the application moved it by itself
            } catch (IOException e) {
                LOG.log(System.Logger.Level.WARNING, "an uploaded file could not be deleted: " + path, e);
            }
        }
    }
}
