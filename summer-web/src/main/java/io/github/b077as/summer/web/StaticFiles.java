package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Status;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;

/**
 * Serves {@code web.static.dir} where no route matches. Nothing outside the directory and nothing hidden is reachable:
 * the path is checked segment by segment, then again after links are resolved.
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

    private final Path root;
    private final String cache;

    StaticFiles(Path directory, String cache) {
        try {
            this.root = directory.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("web.static.dir does not exist: " + directory, e);
        }
        if (!Files.isDirectory(root)) throw new IllegalStateException("web.static.dir is not a directory: " + directory);
        this.cache = cache;
    }

    /** False if there is no such file. */
    boolean serve(Exchange exchange, String[] segments, Guard guard) throws Exception {
        Path file = resolve(segments);
        if (file == null) return false;
        if (guard != null) checkRealName(guard, segments, file);
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
        long size = attributes.size();
        String tag = "W/\"" + Long.toHexString(size) + "-" + Long.toHexString(attributes.lastModifiedTime().toMillis()) + "\"";
        var request = exchange.request();
        var response = exchange.response();
        response.setHeader("ETag", tag).setHeader("Cache-Control", cache).setHeader("Accept-Ranges", "bytes")
                .setHeader("X-Content-Type-Options", "nosniff");
        String known = request.headers().first("If-None-Match");
        if (known != null && matches(known, tag)) {
            response.status(Status.NOT_MODIFIED);
            return true;
        }
        String name = file.getFileName().toString();
        response.contentType(TYPES.getOrDefault(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT), "application/octet-stream"));

        String range = request.headers().first("Range");
        // If-Range needs a strong validator, which a size and a time are not: send the whole file
        Matcher m = range == null || request.headers().contains("If-Range") ? null : ONE_RANGE.matcher(range);
        if (m == null || !m.matches() || m.group(1).isEmpty() && m.group(2).isEmpty()) {
            response.file(file);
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
        response.stream(length, out -> {
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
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
        });
        return true;
    }

    /**
     * A file can answer to names other than its own: another case on Windows and macOS, a short name, a link. The rules for
     * its real path apply too.
     */
    private void checkRealName(Guard guard, String[] segments, Path file) throws Exception {
        List<String> real = new ArrayList<>();
        for (Path part : root.relativize(file)) real.add(part.toString());
        String[] name = real.toArray(String[]::new);
        List<String> asked = new ArrayList<>(Arrays.asList(segments));
        boolean directory = asked.getLast().isEmpty();
        if (directory) asked.set(asked.size() - 1, "index.html");
        if (!real.equals(asked)) guard.check(Access.UNSAID, name);
        else if (directory) guard.checkIndex(segments, name);
    }

    private static boolean matches(String header, String tag) {
        for (String candidate : header.split(",")) {
            String c = candidate.strip();
            if (c.equals("*") || c.equals(tag)) return true;
        }
        return false;
    }

    private Path resolve(String[] segments) {
        Path path = root;
        for (int i = 0; i < segments.length; i++) {
            String s = segments[i];
            if (s.isEmpty() && i == segments.length - 1) s = "index.html";
            if (s.isEmpty() || s.startsWith(".") || s.endsWith(".") || s.endsWith(" ") || DEVICE.matcher(s).matches()
                    || s.chars().anyMatch(c -> c < 0x20 || "/\\:*?\"<>|".indexOf(c) >= 0)) {
                return null;
            }
            try {
                path = path.resolve(s);
            } catch (InvalidPathException e) {   // Linux without a UTF-8 locale has no name for it
                return null;
            }
        }
        try {
            Path real = path.toRealPath();
            if (!real.startsWith(root) || !Files.isRegularFile(real)) return null;
            for (Path part : root.relativize(real)) if (part.toString().startsWith(".")) return null;
            return real;
        } catch (IOException e) {
            return null;
        }
    }
}
