package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.zip.GZIPOutputStream;

/**
 * Serves the files of one folder, on disk or inside the application's jar, where no route matches. Nothing outside the
 * folder and no hidden file is reachable.
 */
final class StaticFiles {
    private static final java.util.regex.Pattern DEVICE = java.util.regex.Pattern.compile("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?");
    private static final java.util.regex.Pattern ONE_RANGE = java.util.regex.Pattern.compile("bytes=(\\d{0,18})-(\\d{0,18})");
    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"), Map.entry("css", "text/css; charset=utf-8"),
            Map.entry("js", "text/javascript; charset=utf-8"), Map.entry("mjs", "text/javascript; charset=utf-8"),
            Map.entry("json", "application/json"), Map.entry("txt", "text/plain; charset=utf-8"), Map.entry("xml", "application/xml"),
            Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("avif", "image/avif"), Map.entry("ico", "image/x-icon"),
            Map.entry("woff", "font/woff"), Map.entry("woff2", "font/woff2"), Map.entry("wasm", "application/wasm"),
            Map.entry("pdf", "application/pdf"), Map.entry("map", "application/json"), Map.entry("webmanifest", "application/manifest+json"),
            Map.entry("mp4", "video/mp4"), Map.entry("webm", "video/webm"), Map.entry("mp3", "audio/mpeg"));

    /** A file of the jar up to this size is sent from memory, a larger one is read from the jar each time. */
    private static final int SMALL = 1 << 20;
    /** A larger file is not compressed here: the build can put a `.gz` beside it. */
    private static final int LARGEST_GZIPPED = 8 << 20;
    /** What the files kept in memory may take together. */
    private static final long KEPT = 32L << 20;

    private final String cache;
    private final Path root;            // null for files in the jar
    private final ClassLoader loader;   // null for files on disk
    private final String folder;
    private final String base;
    private final Map<String, Packed> packed = new ConcurrentHashMap<>();   // only files that exist, so the jar bounds it
    private final AtomicLong kept = new AtomicLong();
    private final Map<String, Gzipped> gzipped = new ConcurrentHashMap<>();
    private List<String> others = List.of();   // folders in this one that belong to other sites

    StaticFiles(Path directory, String cache) {
        try {
            this.root = directory.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("web.static.dir does not exist: " + directory, e);
        }
        if (!Files.isDirectory(root)) throw new IllegalStateException("web.static.dir is not a directory: " + directory);
        this.cache = cache;
        this.loader = null;
        this.folder = null;
        this.base = null;
    }

    private StaticFiles(ClassLoader loader, String folder, URL found, String cache) {
        this.cache = cache;
        this.root = null;
        this.loader = loader;
        this.folder = folder;
        this.base = found.toString().endsWith("/") ? found.toString() : found + "/";
    }

    /** The folder that is served without being asked for, or null if the application itself has none. */
    static StaticFiles standard(ClassLoader loader, String application, String folder, List<String> others, String cache) {
        URL found = loader.getResource(folder);
        if (found == null) return null;
        String type = application.replace('.', '/') + ".class";
        URL own = loader.getResource(type);
        // a native image has no class files, and like a merged jar it is one place
        if (own != null && !found.toString().startsWith(own.toString().substring(0, own.toString().length() - type.length()))) return null;
        StaticFiles files = inside(loader, folder, cache);
        files.others = List.copyOf(others);
        return files;
    }

    /** The files of a folder of {@code src/main/resources}. Before it is packed that is a directory, and served as one. */
    static StaticFiles inside(ClassLoader loader, String folder, String cache) {
        URL found = loader.getResource(folder);
        if (found == null) {
            throw new IllegalStateException("web.static.dir: the application has no folder " + folder + " (src/main/resources/" + folder + ")");
        }
        if (!found.getProtocol().equals("file")) return new StaticFiles(loader, folder, found, cache);
        try {
            return new StaticFiles(Path.of(found.toURI()), cache);
        } catch (URISyntaxException e) {
            throw new IllegalStateException("web.static.dir: " + found, e);
        }
    }

    private interface Source {
        InputStream open() throws IOException;
    }

    /**
     * A file that may be sent.
     *
     * @param real  its own name, which need not be the one that was asked for
     * @param path  where it is on disk, or null
     * @param bytes all of it, if it is small and in the jar
     * @param source reads it, if it is in the jar
     */
    private record Found(List<String> real, long size, String tag, Path path, byte[] bytes, Source source) { }

    /** What stays known about a file of the jar, which cannot change. */
    private record Packed(long size, String tag, byte[] bytes) { }

    /** A file compressed once. No bytes: compressing it does not help. */
    private record Gzipped(String tag, byte[] bytes) { }

    /** What is sent in place of a file to a client that can unpack it. */
    private record Encoded(String encoding, Found file, byte[] bytes) { }

    /** False if there is no such file. */
    boolean serve(Exchange exchange, String[] segments, Guard guard, WebOptions options) throws Exception {
        List<String> asked = names(segments);
        Found file = asked == null ? null : find(asked);
        if (file == null) return false;
        if (file.real().size() > 1 && others.stream().anyMatch(file.real().getFirst()::equalsIgnoreCase)) return false;
        List<String> unpacked = guard == null ? null : packedFrom(file.real());
        if (guard != null) checkRealName(guard, segments, asked, options.spa(), file.real());
        // a compressed copy is the file itself: who may not read that one may not read this one either
        if (unpacked != null) guard.checkFile(unpacked.toArray(String[]::new), options.spa());
        long size = file.size();
        var request = exchange.request();
        var response = exchange.response();
        String name = file.real().getLast();
        String type = TYPES.getOrDefault(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT), "application/octet-stream");
        String range = request.headers().first("Range");
        Encoded encoded = null;
        if (compressible(type)) {
            response.header("Vary", "Accept-Encoding");
            // a range counts in the bytes of the file itself
            if (range == null) encoded = encoded(request.headers().first("Accept-Encoding"), asked, file, options.compressionMinSize());
        }
        String tag = encoded == null ? file.tag() : file.tag().substring(0, file.tag().length() - 1) + "-" + encoded.encoding() + "\"";
        response.setHeader("ETag", tag).setHeader("Cache-Control", cacheFor(file.real(), unpacked, guard, options))
                .setHeader("Accept-Ranges", "bytes").setHeader("X-Content-Type-Options", "nosniff");
        String known = request.headers().first("If-None-Match");
        if (known != null && matches(known, tag)) {
            response.status(Status.NOT_MODIFIED);
            return true;
        }
        response.contentType(type);
        if (encoded != null) {
            response.setHeader("Content-Encoding", encoded.encoding());
            if (encoded.bytes() != null) response.body(encoded.bytes());
            else send(response, encoded.file());
            return true;
        }

        // If-Range needs a strong validator, which this tag is not: send the whole file
        Matcher m = range == null || request.headers().contains("If-Range") ? null : ONE_RANGE.matcher(range);
        if (m == null || !m.matches() || m.group(1).isEmpty() && m.group(2).isEmpty()) {
            send(response, file);
            return true;
        }
        long from;
        long to;
        if (m.group(1).isEmpty()) {   // the last n bytes
            from = Math.max(0, size - Long.parseLong(m.group(2)));
            to = size - 1;
        } else {
            from = Long.parseLong(m.group(1));
            to = m.group(2).isEmpty() ? size - 1 : Math.min(size - 1, Long.parseLong(m.group(2)));
        }
        if (from > to) {
            response.setHeader("Content-Range", "bytes */" + size);
            response.status(Status.RANGE_NOT_SATISFIABLE);
            return true;
        }
        long length = to - from + 1;
        long start = from;
        response.status(Status.PARTIAL_CONTENT).setHeader("Content-Range", "bytes " + from + "-" + to + "/" + size);
        response.stream(length, out -> copy(file, start, length, out));
        return true;
    }

    /** The file that this one is a {@code .gz} or {@code .br} copy of, by its real name, or null. */
    private List<String> packedFrom(List<String> real) throws IOException {
        String name = real.getLast();
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".gz") && !lower.endsWith(".br")) return null;
        List<String> names = new ArrayList<>(real);
        names.set(names.size() - 1, name.substring(0, name.length() - 3));
        Found original = find(names);
        return original == null ? null : original.real();
    }

    private Found find(List<String> names) throws IOException {
        return root != null ? onDisk(names) : inJar(names);
    }

    private static void send(Response response, Found file) throws IOException {
        if (file.path() != null) response.file(file.path());
        else if (file.bytes() != null) response.body(file.bytes());
        else response.stream(file.size(), out -> copy(file, 0, file.size(), out));
    }

    /** A year for what has its version in its name. What only some may read is not for a shared cache. */
    private String cacheFor(List<String> real, List<String> unpacked, Guard guard, WebOptions options) {
        String path = String.join("/", real);
        if (path.endsWith(".html") || options.immutable().stream().noneMatch(path::startsWith)) return cache;
        boolean open = guard == null || guard.openFile(real.toArray(String[]::new), options.spa())
                && (unpacked == null || guard.openFile(unpacked.toArray(String[]::new), options.spa()));
        return (open ? "public" : "private") + ", max-age=31536000, immutable";
    }

    private static boolean compressible(String type) {
        return type.startsWith("text/") || type.startsWith("application/json") || type.startsWith("application/xml")
                || type.startsWith("application/manifest+json") || type.startsWith("image/svg+xml") || type.startsWith("application/wasm");
    }

    /**
     * `name.br` or `name.gz` beside the file, if the build made them and they are not older than it, and otherwise the file
     * compressed here, once. Null to send it as it is.
     */
    private Encoded encoded(String accepted, List<String> asked, Found file, int minSize) throws IOException {
        if (accepted == null) return null;
        for (String[] form : new String[][] {{"br", ".br"}, {"gzip", ".gz"}}) {
            if (Accept.quality(accepted, form[0]) <= 0) continue;
            List<String> names = new ArrayList<>(asked);
            names.set(names.size() - 1, names.getLast() + form[1]);
            Found beside = find(names);
            if (beside != null && beside.real().getLast().equals(file.real().getLast() + form[1])
                    && (beside.path() == null || Files.getLastModifiedTime(beside.path()).compareTo(Files.getLastModifiedTime(file.path())) >= 0)) {
                return new Encoded(form[0], beside, null);
            }
        }
        if (Accept.quality(accepted, "gzip") <= 0 || file.size() < minSize || file.size() > LARGEST_GZIPPED) return null;
        byte[] bytes = gzip(file);
        return bytes == null ? null : new Encoded("gzip", null, bytes);
    }

    private byte[] gzip(Found file) {
        String key = String.join("/", file.real());
        Gzipped done = gzipped.get(key);
        if (done == null || !done.tag().equals(file.tag())) {
            if (kept.get() >= KEPT) return null;
            done = gzipped.compute(key, (k, old) -> {
                if (old != null && old.tag().equals(file.tag())) return old;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
                    copy(file, 0, file.size(), gzip);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                byte[] bytes = out.size() < file.size() ? out.toByteArray() : null;
                kept.addAndGet((bytes == null ? 0 : bytes.length) - (old == null || old.bytes() == null ? 0 : old.bytes().length));
                return new Gzipped(file.tag(), bytes);
            });
        }
        return done.bytes();
    }

    private static void copy(Found file, long start, long length, java.io.OutputStream out) throws IOException {
        if (file.bytes() != null) {
            out.write(file.bytes(), (int) start, (int) length);
            return;
        }
        if (file.path() == null) {
            try (InputStream in = file.source().open()) {
                in.skipNBytes(start);
                byte[] buffer = new byte[16 * 1024];
                for (long left = length; left > 0; ) {
                    int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                    if (read < 0) throw new IOException("file shrank while it was sent");
                    out.write(buffer, 0, read);
                    left -= read;
                }
            }
            return;
        }
        try (FileChannel channel = FileChannel.open(file.path(), StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.allocate(16 * 1024);
            for (long at = start, left = length; left > 0; ) {
                buffer.clear().limit((int) Math.min(buffer.capacity(), left));
                int read = channel.read(buffer, at);
                if (read < 0) throw new IOException("file shrank while it was sent");
                out.write(buffer.array(), 0, read);
                at += read;
                left -= read;
            }
        }
    }

    /**
     * A file can answer to names other than its own: another case on Windows and macOS, a short name, a link. The rules for
     * its real path apply too.
     */
    private static void checkRealName(Guard guard, String[] segments, List<String> asked, boolean front, List<String> real) throws Exception {
        String[] name = real.toArray(String[]::new);
        if (!real.equals(asked)) guard.checkFile(name, front);
        else if (segments[segments.length - 1].isEmpty()) guard.checkIndex(segments, name);
    }

    private static boolean matches(String header, String tag) {
        for (String candidate : header.split(",")) {
            String c = candidate.strip();
            if (c.equals("*") || c.equals(tag)) return true;
        }
        return false;
    }

    /** The path of the file that is asked for, or null if no file that may be served is called so. */
    private static List<String> names(String[] segments) {
        List<String> names = new ArrayList<>(Arrays.asList(segments));
        if (names.getLast().isEmpty()) names.set(names.size() - 1, "index.html");
        for (String s : names) {
            if (s.isEmpty() || s.startsWith(".") || s.endsWith(".") || s.endsWith(" ") || DEVICE.matcher(s).matches()
                    || s.chars().anyMatch(c -> c < 0x20 || "/\\:*?\"<>|".indexOf(c) >= 0)) {
                return null;
            }
        }
        return names;
    }

    private Found onDisk(List<String> names) {
        Path path = root;
        try {
            for (String name : names) path = path.resolve(name);
        } catch (InvalidPathException e) {   // Linux without a UTF-8 locale has no name for it
            return null;
        }
        try {
            Path file = path.toRealPath();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) return null;
            List<String> real = new ArrayList<>();
            for (Path part : root.relativize(file)) {
                if (part.toString().startsWith(".")) return null;
                real.add(part.toString());
            }
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            long size = attributes.size();
            return new Found(real, size, "W/\"" + Long.toHexString(size) + "-" + Long.toHexString(attributes.lastModifiedTime().toMillis()) + "\"",
                    file, null, null);
        } catch (IOException e) {
            return null;
        }
    }

    /** A jar knows a file by exactly one name, so the name that was asked for is the real one. */
    private Found inJar(List<String> names) throws IOException {
        String name = folder + "/" + String.join("/", names);
        Source source = () -> {
            InputStream in = loader.getResourceAsStream(name);
            if (in == null) throw new IOException(name + " is gone from the application");
            return in;
        };
        Packed file = packed.get(name);
        if (file == null) {
            URL found = loader.getResource(name);
            // of the same jar as the folder, and not a folder itself, which a jar finds without its slash too
            if (found == null || !found.toString().startsWith(base) || loader.getResource(name + "/") != null) return null;
            file = read(source);
            if (packed.putIfAbsent(name, file) != null && file.bytes() != null) kept.addAndGet(-file.size());     // another request was first
        }
        byte[] bytes = file.bytes();
        if (bytes == null && file.size() <= SMALL) {
            try (InputStream in = source.open()) {
                bytes = in.readAllBytes();
            }
        }
        return new Found(names, file.size(), file.tag(), null, bytes, source);
    }

    /** The tag comes from the content: the times in a jar are often all the same. */
    private Packed read(Source source) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = source.open()) {
            byte[] start = in.readNBytes(SMALL + 1);
            digest.update(start);
            long size = start.length;
            byte[] buffer = new byte[16 * 1024];
            for (int read; (read = in.read(buffer)) > 0; size += read) digest.update(buffer, 0, read);
            String tag = "W/\"" + HexFormat.of().formatHex(digest.digest(), 0, 12) + "\"";
            boolean keep = size <= SMALL && kept.addAndGet(size) <= KEPT;
            if (size <= SMALL && !keep) kept.addAndGet(-size);
            return new Packed(size, tag, keep ? start : null);
        }
    }
}
