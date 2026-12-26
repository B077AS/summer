package io.github.b077as.summer.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A form that is read while it arrives has to mean what the same bytes in memory mean. */
class MultipartTest {
    @TempDir Path dir;
    private static final String TYPE = "multipart/form-data; boundary=XX";

    /** Gives as few bytes at a time as the network might. */
    private static InputStream slowly(byte[] all, Random random) {
        return new ByteArrayInputStream(all) {
            @Override public synchronized int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(len, 1 + random.nextInt(random.nextBoolean() ? 3 : 5000))); }
        };
    }

    private static String describe(Form form) throws IOException {
        StringBuilder out = new StringBuilder();
        for (String name : List.of("title", "file", "")) {
            out.append(name).append('=').append(form.fields(name));
            for (Upload u : form.files(name)) {
                out.append(' ').append(u.name()).append('/').append(u.filename()).append('/').append(u.contentType()).append('/').append(u.size())
                        .append('/').append(Arrays.hashCode(u.bytes())).append('/').append(Arrays.hashCode(u.stream().readAllBytes()));
            }
            out.append('\n');
        }
        return out.toString();
    }

    private interface Parsing {
        Form parse() throws IOException;
    }

    private static String outcome(Parsing parsing) throws IOException {
        try {
            return describe(parsing.parse());
        } catch (HttpError e) {
            return e.status() + " " + e.getMessage();
        }
    }

    private static byte[] part(String headers, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("--XX\r\n" + headers + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.writeBytes(content);
        out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static byte[] form(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        out.writeBytes("--XX--\r\n".getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    @Test void readingAsItArrivesMeansTheSame() throws Exception {
        Spool.Disk disk = new Spool.Disk(dir, 1L << 30);
        Random random = new Random(3);
        byte[] near = "\r\n--X\r\n--XY\r\n-\r\r\n--".getBytes(StandardCharsets.UTF_8);       // almost the end of a part, over and over
        for (int round = 0; round < 3000; round++) {
            byte[] content = new byte[random.nextInt(round % 50 == 0 ? 200_000 : 300)];
            for (int i = 0; i < content.length; i++) content[i] = random.nextInt(3) == 0 ? (byte) random.nextInt() : near[i % near.length];
            byte[] whole = form(part("Content-Disposition: form-data; name=\"title\"", "h\u00e9llo".getBytes(StandardCharsets.UTF_8)),
                    part("Content-Disposition: form-data; name=\"file\"; filename=\"..\\..\\a.txt\"\r\nContent-Type: text/plain", content),
                    part("Content-Disposition: form-data; name=\"file\"; filename=\"\"", new byte[0]),
                    part("Content-Disposition: form-data; name=\"\"", new byte[0]));
            if (round % 2 == 1) {
                whole = Arrays.copyOf(whole, 1 + random.nextInt(whole.length));
                for (int i = random.nextInt(4); i > 0; i--) whole[random.nextInt(whole.length)] = (byte) "-\r\n\";=X\0a\u00ff".charAt(random.nextInt(10));
            }
            byte[] sent = whole;
            int parts = random.nextInt(10) == 0 ? 2 : 100;
            Spool spool = new Spool(disk);
            assertEquals(outcome(() -> Multipart.parse(TYPE, sent, parts)), outcome(() -> Multipart.parse(TYPE, slowly(sent, random), parts, spool)), "round " + round);
            spool.delete();
            assertEquals(0, disk.used());
        }
        try (var left = Files.list(dir)) {
            assertEquals(0, left.count(), "whatever became of the form, its files are gone");
        }
    }

    @Test void textIsNotAWayAroundTheMemoryLimit() throws Exception {
        byte[] large = form(part("Content-Disposition: form-data; name=\"a\"", new byte[Multipart.MAX_TEXT - 10]),
                part("Content-Disposition: form-data; name=\"b\"", new byte[11]));
        HttpError e = assertThrows(HttpError.class, () -> Multipart.parse(TYPE, new ByteArrayInputStream(large), 100, new Spool(new Spool.Disk(dir, 100))));
        assertEquals(413, e.status().code());
        byte[] headers = form(part("Content-Disposition: form-data; name=\"a\"\r\nX: " + "x".repeat(5000), new byte[1]));
        assertThrows(BadRequest.class, () -> Multipart.parse(TYPE, new ByteArrayInputStream(headers), 100, new Spool(new Spool.Disk(dir, 100))));
    }

    @Test void uploadsShareTheDisk() throws Exception {
        Spool.Disk disk = new Spool.Disk(dir, 250_000);
        byte[] one = form(part("Content-Disposition: form-data; name=\"file\"; filename=\"a\"", new byte[100_000]));
        Spool first = new Spool(disk);
        Spool second = new Spool(disk);
        Spool third = new Spool(disk);
        Multipart.parse(TYPE, new ByteArrayInputStream(one), 100, first);
        Multipart.parse(TYPE, new ByteArrayInputStream(one), 100, second);
        assertEquals(503, assertThrows(HttpError.class, () -> Multipart.parse(TYPE, new ByteArrayInputStream(one), 100, third)).status().code());
        third.delete();
        first.delete();
        Multipart.parse(TYPE, new ByteArrayInputStream(one), 100, third);
        third.delete();
        second.delete();
        assertEquals(0, disk.used());
    }

    @Test void savingKeepsAFileAndNeverReplacesOne() throws Exception {
        byte[] content = new byte[100_000];
        new Random(1).nextBytes(content);
        byte[] body = form(part("Content-Disposition: form-data; name=\"file\"; filename=\"a\"", content));
        for (boolean memory : new boolean[] {true, false}) {
            Path target = dir.resolve("kept-" + memory);
            Path existing = Files.writeString(dir.resolve("mine-" + memory), "mine");
            Path again = dir.resolve("again-" + memory);
            Spool spool = new Spool(new Spool.Disk(dir, 1 << 20));
            Upload file = (memory ? Multipart.parse(TYPE, body, 100) : Multipart.parse(TYPE, new ByteArrayInputStream(body), 100, spool)).file("file").orElseThrow();
            assertThrows(FileAlreadyExistsException.class, () -> file.saveTo(existing));
            assertEquals("mine", Files.readString(existing));
            file.saveTo(target);
            file.saveTo(again);
            assertArrayEquals(content, file.bytes(), "it can still be read");
            spool.delete();
            assertArrayEquals(content, Files.readAllBytes(target));
            assertArrayEquals(content, Files.readAllBytes(again));
            assertThrows(IOException.class, () -> file.saveTo(dir.resolve("no/such/folder")));
            if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
                Path ordinary = Files.createFile(dir.resolve("ordinary-" + memory));
                assertEquals(Files.getPosixFilePermissions(ordinary), Files.getPosixFilePermissions(target), "as any new file");
            }
        }
        try (var left = Files.list(dir)) {
            assertFalse(left.anyMatch(p -> p.getFileName().toString().startsWith("summer-upload")));
        }
        assertTrue(Files.exists(dir));
    }
}
