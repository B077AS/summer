package io.github.b077as.summer.maven;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Writes the application and its libraries as one jar, or as a thin jar next to a {@code lib} folder. The order is that of the
 * class path, application first. The same input gives the same bytes.
 */
final class JarBuilder {
    /** One library, and what to call it. */
    record Library(String name, Path file) { }

    static final class Conflict extends IOException {
        private static final long serialVersionUID = 1L;

        Conflict(String message) { super(message); }
    }

    private static final LocalDateTime TIME = LocalDateTime.of(1980, 1, 1, 0, 0);
    private static final Pattern VERSIONED = Pattern.compile("META-INF/versions/\\d+/(.+)");
    private static final Pattern SIGNATURE = Pattern.compile("META-INF/([^/]+\\.(SF|RSA|DSA|EC)|SIG-[^/]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEGAL = Pattern.compile("(META-INF/)?((LICEN[SC]E|NOTICE|COPYING|COPYRIGHT|DEPENDENCIES|AL2|LGPL)[^/]*)", Pattern.CASE_INSENSITIVE);
    /** Lists, of which the program wants the lines of all libraries. Netty's names the version of each of its jars. */
    private static final Pattern JOINED = Pattern.compile("META-INF/services/.+|META-INF/io\\.netty\\.versions\\.properties");
    private static final Pattern NATIVE = Pattern.compile(".*\\.(so|dll|dylib|jnilib)");
    private static final Pattern NATIVE_IMAGE = Pattern.compile("META-INF/native-image/([^/]+)");

    private final Path classes;
    private final List<Library> libraries;
    private final Manifest manifest = new Manifest();
    private final Set<String> keepFirst;
    private final Consumer<String> log;
    private final Consumer<String> warn;

    /** Who wrote an entry, and a checksum of it. */
    private record Written(String by, long crc, int size) { }

    private final Map<String, Written> written = new HashMap<>();
    private final Set<String> directories = new HashSet<>();
    private final Map<String, Set<String>> joined = new TreeMap<>();
    private final Map<String, List<String>> conflicts = new LinkedHashMap<>();
    private boolean multiRelease;
    private boolean nativeCode;

    JarBuilder(Path classes, List<Library> libraries, String mainClass, Map<String, String> attributes, Set<String> keepFirst,
               Consumer<String> log, Consumer<String> warn) {
        this.classes = classes;
        this.libraries = libraries;
        this.keepFirst = keepFirst;
        this.log = log;
        this.warn = warn;
        Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.put(Attributes.Name.MAIN_CLASS, mainClass);
        attributes.forEach(main::putValue);
    }

    /** Everything in one jar. */
    void merged(Path target) throws IOException {
        for (Library library : libraries) look(library, true);
        if (multiRelease) manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
        write(target, out -> {
            application(out);
            for (Library library : libraries) library(library, out);
            for (Map.Entry<String, Set<String>> list : joined.entrySet()) {
                put(out, list.getKey(), (String.join("\n", list.getValue()) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            if (!conflicts.isEmpty()) throw new Conflict(describeConflicts());
        });
    }

    /** {@code folder/name.jar} and {@code folder/lib/*.jar}, untouched. */
    void withLibFolder(Path folder, String name) throws IOException {
        Path lib = Files.createDirectories(folder.resolve("lib"));
        Set<String> names = new LinkedHashSet<>();
        StringJoiner classPath = new StringJoiner(" ");
        for (Library library : libraries) {
            look(library, false);
            String file = library.file().getFileName().toString();
            if (!names.add(file)) {
                file = library.name().replaceAll("[^\\w.-]", "-") + "-" + file;
                if (!names.add(file)) throw new IOException("two libraries are both called " + file);
            }
            Files.copy(library.file(), lib.resolve(file), StandardCopyOption.REPLACE_EXISTING);
            classPath.add("lib/" + encode(file));
        }
        try (Stream<Path> old = Files.list(lib)) {    // of an earlier build
            for (Path file : old.toList()) {
                String is = file.getFileName().toString();
                if (is.endsWith(".jar") && !names.contains(is)) Files.delete(file);
            }
        }
        if (!libraries.isEmpty()) manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath.toString());
        write(folder.resolve(name + ".jar"), out -> {
            application(out);
            for (Map.Entry<String, Set<String>> list : joined.entrySet()) {
                put(out, list.getKey(), (String.join("\n", list.getValue()) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        });
    }

    private static String encode(String file) throws IOException {
        try {
            return new URI(null, null, "/" + file, null).getRawPath().substring(1);
        } catch (URISyntaxException e) {
            throw new IOException("no valid file name: " + file, e);
        }
    }

    private interface Content {
        void write(JarOutputStream out) throws IOException;
    }

    /** Next to the target first: a build that fails leaves the old jar, never half a new one. */
    private void write(Path target, Content content) throws IOException {
        if (nativeCode) manifest.getMainAttributes().putIfAbsent(new Attributes.Name("Enable-Native-Access"), "ALL-UNNAMED");
        Files.createDirectories(target.getParent());
        Path unfinished = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(unfinished)); JarOutputStream out = new JarOutputStream(file)) {
                directoriesOf(JarFile.MANIFEST_NAME, out);
                out.putNextEntry(entry(JarFile.MANIFEST_NAME));
                manifest.write(out);
                out.closeEntry();
                content.write(out);
            }
            try {
                Files.move(unfinished, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (FileSystemException e) {
                throw new IOException("cannot replace " + target + ": is it still running?", e);
            }
        } finally {
            Files.deleteIfExists(unfinished);
        }
    }

    /** What has to be known before the manifest is written. */
    private void look(Library library, boolean merging) throws IOException {
        try (ZipFile jar = open(library)) {
            boolean signed = false;
            for (ZipEntry e : Collections.list(jar.entries())) {
                nativeCode |= NATIVE.matcher(e.getName()).matches();
                signed |= SIGNATURE.matcher(e.getName()).matches();
            }
            multiRelease |= isMultiRelease(jar);
            if (signed && merging) {
                warn.accept(library.name() + " is signed, and its signature does not survive merging. Oracle's Java refuses the ciphers of a"
                        + " provider without one (BouncyCastle). If you use those, set <libFolder>true</libFolder>");
            }
        }
    }

    private static ZipFile open(Library library) throws IOException {
        if (!Files.isRegularFile(library.file())) {
            throw new IOException(library.name() + " is no jar yet: " + library.file() + ". Run at least the package phase for it, or install it");
        }
        return new ZipFile(library.file().toFile());
    }

    private static boolean isMultiRelease(ZipFile jar) throws IOException {
        ZipEntry e = jar.getEntry(JarFile.MANIFEST_NAME);
        if (e == null) return false;
        try (InputStream in = jar.getInputStream(e)) {
            return "true".equalsIgnoreCase(new Manifest(in).getMainAttributes().getValue(Attributes.Name.MULTI_RELEASE));
        }
    }

    private void application(JarOutputStream out) throws IOException {
        List<Path> files;
        try (Stream<Path> all = Files.walk(classes)) {
            files = all.filter(Files::isRegularFile).toList();
        }
        Map<String, Path> sorted = new TreeMap<>();    // a file system lists in any order
        for (Path file : files) sorted.put(classes.relativize(file).toString().replace('\\', '/'), file);
        for (Map.Entry<String, Path> file : sorted.entrySet()) {
            if (!isDropped(file.getKey())) add(out, file.getKey(), Files.readAllBytes(file.getValue()), null);
        }
    }

    private void library(Library library, JarOutputStream out) throws IOException {
        try (ZipFile jar = open(library)) {
            boolean versions = isMultiRelease(jar);
            for (ZipEntry e : Collections.list(jar.entries())) {
                String name = e.getName();
                if (e.isDirectory() || isDropped(name)) continue;
                // only the application's own change files run on its database: in one jar these would count as its own
                if (PrepareMojo.CHANGE_FILE.matcher(name).matches()) {
                    warn.accept(library.name() + " has " + name + ", which is left out: change files are run from the application itself only");
                    continue;
                }
                Matcher versioned = VERSIONED.matcher(name);
                if (versioned.matches()) {
                    // Without the attribute Java never looked at them, and the merged jar has it. And a class that something
                    // earlier on the class path replaces must stay replaced on every Java version.
                    Written base = written.get(versioned.group(1));
                    if (!versions || base != null && !base.by().equals(library.name())) continue;
                }
                Matcher legal = LEGAL.matcher(name);
                Matcher hints = NATIVE_IMAGE.matcher(name);
                if (legal.matches()) name = "META-INF/licenses/" + library.name().replace(':', '/') + "/" + legal.group(2);
                else if (hints.matches()) name = "META-INF/native-image/" + library.name().replace(':', '/') + "/" + hints.group(1);
                try (InputStream in = jar.getInputStream(e)) {
                    add(out, name, in.readAllBytes(), library.name());
                }
            }
        }
    }

    /** Files that describe the jar they were in, and would be wrong in another. */
    private static boolean isDropped(String name) {
        return name.equals(JarFile.MANIFEST_NAME) || name.equals("META-INF/INDEX.LIST") || name.endsWith("OSGI-INF/MANIFEST.MF")
                || name.equals("module-info.class") || name.startsWith("META-INF/versions/") && name.endsWith("/module-info.class")
                || SIGNATURE.matcher(name).matches();
    }

    /** @param library null for the application */
    private void add(JarOutputStream out, String name, byte[] content, String library) throws IOException {
        if (JOINED.matcher(name).matches()) {
            Set<String> lines = joined.computeIfAbsent(name, k -> new LinkedHashSet<>());
            new String(content, StandardCharsets.UTF_8).lines().map(line -> line.replaceFirst("#.*", "").strip())
                    .filter(line -> !line.isEmpty()).forEach(lines::add);
            return;
        }
        CRC32 crc = new CRC32();
        crc.update(content);
        Written now = new Written(library == null ? "" : library, crc.getValue(), content.length);
        Written first = written.putIfAbsent(name, now);
        if (first == null) {
            put(out, name, content);
        } else if (first.crc() != now.crc() || first.size() != now.size()) {
            if (first.by().isEmpty()) log.accept("the application's " + name + " is used, not the one in " + library);
            else if (!keepFirst.contains(name)) conflicts.computeIfAbsent(first.by() + " and " + library, k -> new ArrayList<>()).add(name);
        }
    }

    private String describeConflicts() {
        StringBuilder text = new StringBuilder("libraries contain different files of the same name, and one jar has room for one of each:");
        conflicts.forEach((jars, files) -> {
            text.append("\n  ").append(jars).append(": ").append(String.join(", ", files.subList(0, Math.min(5, files.size()))));
            if (files.size() > 5) text.append(String.format(Locale.ROOT, " and %d more", files.size() - 5));
        });
        return text.append("\nExclude one of the two, name the files under <keepFirst> to take those of the first, or set <libFolder>true</libFolder>").toString();
    }

    private void put(JarOutputStream out, String name, byte[] content) throws IOException {
        directoriesOf(name, out);
        out.putNextEntry(entry(name));
        out.write(content);
        out.closeEntry();
    }

    /** Some libraries look for a folder, not for a file in it. */
    private void directoriesOf(String name, JarOutputStream out) throws IOException {
        for (int slash = name.indexOf('/'); slash >= 0; slash = name.indexOf('/', slash + 1)) {
            String directory = name.substring(0, slash + 1);
            if (!directories.add(directory)) continue;
            out.putNextEntry(entry(directory));
            out.closeEntry();
        }
    }

    private static ZipEntry entry(String name) {
        ZipEntry e = new ZipEntry(name);
        e.setTimeLocal(TIME);
        return e;
    }
}
