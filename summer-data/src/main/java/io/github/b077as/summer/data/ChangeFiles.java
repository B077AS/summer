package io.github.b077as.summer.data;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The application's own SQL files, in {@code db/changes} of its resources or in a folder. Each runs once. What {@code summer_changes} keeps of one is its
 * name, a checksum of its statements, and, when it failed where that cannot be taken back, how many of them had run.
 */
final class ChangeFiles {
    private static final System.Logger LOG = System.getLogger(Schema.class.getName());

    /** As the first line of a file: it corrects what an older version left, and a new database has nothing of that. */
    private static final String OLD_DATA = "-- only for existing data";

    /** A line of the record while the first start of a new database has not come to its end. No file can have the name. */
    private static final String NEW = "(new)";

    /** A file that is to run, from its statement number {@code done} on. */
    record Change(String name, List<String> statements, int done, boolean recorded) {
        List<String> todo() { return statements.subList(done, statements.size()); }

        /** The record once the first {@code ran} statements have run. */
        String record(int ran, boolean there) {
            String stopped = ran == statements.size() ? "null" : String.valueOf(ran);
            String sum = literal(checksum(statements, ran));
            return there ? "update summer_changes set checksum = " + sum + ", stopped = " + stopped + " where name = " + literal(name)
                    : insert(name, sum, stopped);
        }
    }

    /** A line of the record. An earlier version kept only the name. */
    private record Ran(String checksum, Integer stopped) { }

    final List<Change> pending = new ArrayList<>();
    /** Statements that only bring the record up to date: nothing of the application's is touched. */
    final List<String> record = new ArrayList<>();
    /** Whether the database has none of the application's data yet. */
    boolean fresh;
    /** Whether an earlier start of a new database did not come to its end. */
    boolean unfinished;

    /**
     * @param files   as {@link #files} gives them
     * @param folder  what a message names them by
     * @param columns those of {@code summer_changes}, or null if there is no such table
     */
    static ChangeFiles read(Map<String, String> files, Path folder, Connection c, Set<String> columns, boolean noTables, boolean apply) throws SQLException {
        ChangeFiles out = new ChangeFiles();
        Map<String, Ran> ran = new LinkedHashMap<>();
        if (columns != null) {
            boolean full = columns.contains("checksum") && columns.contains("stopped");
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("select name" + (full ? ", checksum, stopped" : "") + " from summer_changes")) {
                while (r.next()) {
                    String sum = full ? r.getString(2) : null;
                    Integer stopped = null;
                    if (full) {
                        int n = r.getInt(3);
                        if (!r.wasNull()) stopped = n;
                    }
                    ran.put(r.getString(1), new Ran(sum, stopped));
                }
            }
        }
        out.unfinished = ran.containsKey(NEW);
        out.fresh = noTables || apply && out.unfinished;
        for (var file : files.entrySet()) {
            String name = file.getKey();
            String text = file.getValue();
            List<String> statements = statements(text);
            Ran had = ran.get(name);
            if (had == null) {
                String old = renamed(ran, files.keySet(), statements);
                if (old != null) {
                    had = ran.remove(old);
                    out.record.add("update summer_changes set name = " + literal(name) + " where name = " + literal(old));
                    LOG.log(System.Logger.Level.WARNING, name + " has the statements of " + old + ", which ran here and is gone: "
                            + "it is taken for the same file under a new name, and does not run again");
                }
            }
            if (had == null) {
                if (out.fresh && text.lines().map(String::strip).filter(l -> !l.isEmpty()).findFirst().orElse("").equalsIgnoreCase(OLD_DATA)) {
                    out.record.add(insert(name, literal(checksum(statements, statements.size())), "null"));
                } else {
                    out.pending.add(new Change(name, statements, 0, false));
                }
            } else if (had.checksum() == null) {
                // from a version that kept no checksum: what is in the file now is taken for what ran
                out.record.add(new Change(name, statements, 0, true).record(statements.size(), true));
            } else {
                int done = had.stopped() == null ? statements.size() : had.stopped();
                if (done > statements.size() || !had.checksum().equals(checksum(statements, done))) {
                    throw new DataException(had.stopped() == null
                            ? folder.resolve(name) + " has changed since it ran on this database, and it does not run again. Put it back as it "
                            + "was, and write what is new into a file of its own. (To run the whole file once more, delete its line in summer_changes.)"
                            : folder.resolve(name) + ": " + done + " of its statements ran on this database before one failed, and they have "
                            + "changed since. Put those back as they were: only what comes after them can be changed.");
                }
                if (had.stopped() == null) continue;
                Change change = new Change(name, statements, done, true);
                if (change.todo().isEmpty()) out.record.add(change.record(done, true));
                else out.pending.add(change);
            }
        }
        ran.forEach((name, had) -> {
            if (had.stopped() != null && !files.containsKey(name)) {
                LOG.log(System.Logger.Level.WARNING, name + " is gone, and only " + had.stopped() + " of its statements ran here");
            }
        });
        return out;
    }

    /** The statements of everything that is to run. */
    Stream<String> statements() { return pending.stream().flatMap(x -> x.todo().stream()); }

    /** A new database stays one until a start has come to its end: a file that fails can then still be marked as for old data. */
    String startNew() { return insert(NEW, "null", "null"); }

    String endNew() { return "delete from summer_changes where name = " + literal(NEW); }

    private static String insert(String name, String sum, String stopped) {
        return "insert into summer_changes (name, checksum, stopped) values (" + literal(name) + ", " + sum + ", " + stopped + ")";
    }

    private static String literal(String text) { return "'" + text.replace("'", "''") + "'"; }

    /**
     * The files of a new start, by name: those of the folder, or else those the application carries under the same path,
     * which is how they are in its jar. Without the mark that Windows editors put first, and with one kind of line ending,
     * so that both systems run the same.
     *
     * @param application the class whose own resources count, never those of a library; null for the folder only
     */
    static Map<String, String> files(Path folder, Class<?> application) {
        try {
            Map<String, String> onDisk = new TreeMap<>();
            if (Files.isDirectory(folder)) listed(folder, onDisk);
            Map<String, String> carried = carried(folder, application);
            if (!onDisk.isEmpty() && !carried.isEmpty() && !onDisk.equals(carried)) {
                throw new DataException("there are change files in the folder " + folder.toAbsolutePath() + " and in the application, "
                        + "and they are not the same: keep them in one place (src/main/resources/db/changes is part of the jar)");
            }
            return onDisk.isEmpty() ? carried : onDisk;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> carried(Path folder, Class<?> application) throws IOException, URISyntaxException {
        Map<String, String> out = new TreeMap<>();
        if (application == null || folder.isAbsolute()) return out;
        String path = folder.normalize().toString().replace('\\', '/');
        ClassLoader loader = application.getClassLoader();
        String type = application.getName().replace('.', '/') + ".class";
        URL own = loader.getResource(type);
        // a native image has no class files, and like a merged jar it is one place
        String root = own == null ? null : own.toString().substring(0, own.toString().length() - type.length());
        for (URL found : Collections.list(loader.getResources(path))) {
            if (root == null || found.toString().startsWith(root)) listed(found, out);
        }
        return out;
    }

    /** The {@code .sql} files right in a folder of the class path: a directory, a jar, or what a native image has. */
    private static void listed(URL folder, Map<String, String> out) throws IOException, URISyntaxException {
        switch (folder.getProtocol()) {
            case "file" -> listed(Path.of(folder.toURI()), out);
            case "jar" -> {
                JarURLConnection connection = (JarURLConnection) folder.openConnection();
                connection.setUseCaches(false);      // or closing it takes the jar from whoever else reads it
                try (JarFile jar = connection.getJarFile()) {
                    String entry = connection.getEntryName();
                    String prefix = entry.endsWith("/") ? entry : entry + "/";
                    for (JarEntry file : Collections.list(jar.entries())) {
                        String name = file.getName();
                        if (!name.startsWith(prefix) || !name.endsWith(".sql") || name.indexOf('/', prefix.length()) >= 0) continue;
                        try (InputStream in = jar.getInputStream(file)) {
                            out.put(name.substring(prefix.length()), text(in.readAllBytes()));
                        }
                    }
                }
            }
            default -> {
                try (FileSystem _ = FileSystems.newFileSystem(folder.toURI(), Map.of())) {
                    listed(Path.of(folder.toURI()), out);
                }
            }
        }
    }

    private static void listed(Path folder, Map<String, String> out) throws IOException {
        try (Stream<Path> all = Files.list(folder)) {
            for (Path file : all.filter(p -> p.getFileName().toString().endsWith(".sql")).toList()) {
                out.put(file.getFileName().toString(), text(Files.readAllBytes(file)));
            }
        }
    }

    private static String text(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        return (text.startsWith("\uFEFF") ? text.substring(1) : text).replace("\r\n", "\n");
    }

    /** The line of the record that a file without one had before: its statements, under a name no file has any more. */
    private static String renamed(Map<String, Ran> ran, Set<String> files, List<String> statements) {
        for (var line : ran.entrySet()) {
            Ran had = line.getValue();
            if (files.contains(line.getKey()) || had.checksum() == null) continue;
            int done = had.stopped() == null ? statements.size() : had.stopped();
            if (done > 0 && done <= statements.size() && had.checksum().equals(checksum(statements, done))) return line.getKey();
        }
        return null;
    }

    /** Of the first {@code n} statements. Comments are gone already, and how the rest is spaced makes no difference. */
    private static String checksum(List<String> statements, int n) {
        try {
            MessageDigest sum = MessageDigest.getInstance("SHA-256");
            for (String statement : statements.subList(0, n)) {
                sum.update(spacedOnce(statement).getBytes(StandardCharsets.UTF_8));
                sum.update((byte) 0);
            }
            return HexFormat.of().formatHex(sum.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String spacedOnce(String statement) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < statement.length()) {
            int end = quoted(statement, i);
            if (end >= 0) {
                out.append(statement, i, end);
                i = end;
                continue;
            }
            char c = statement.charAt(i++);
            if (!Character.isWhitespace(c)) out.append(c);
            else if (!out.isEmpty() && out.charAt(out.length() - 1) != ' ') out.append(' ');
        }
        return out.toString();
    }

    /** Where the quoted text that begins here ends, or -1 if none does. */
    private static int quoted(String text, int i) {
        char c = text.charAt(i);
        if (c == '\'' || c == '"' || c == '`') {
            int end = text.indexOf(c, i + 1);
            return end < 0 ? text.length() : end + 1;
        }
        int end = c == '$' ? NamedSql.dollarQuoted(text, i) : 0;
        return end > 0 ? end : -1;
    }

    /** What has statements of its own inside, between {@code begin} and {@code end}. */
    private static final Pattern ROUTINE = Pattern.compile("(?is)\\s*create\\s+(or\\s+replace\\s+)?(definer\\s*=\\s*\\S+\\s+)?"
            + "((temp|temporary|constraint)\\s+)?(trigger|procedure|function|event)\\b.*");

    static boolean routine(CharSequence statement) { return ROUTINE.matcher(statement).matches(); }

    /**
     * Splits a script at the semicolons that are not inside quotes, comments, {@code $$} or the body of a trigger or
     * procedure. Comments are left out, but for those that the database reads: {@code /*!} and {@code /*+}.
     */
    static List<String> statements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;              // of begin and case
        String word = "";           // the last one
        int i = 0;
        while (i < script.length()) {
            char c = script.charAt(i);
            int end = quoted(script, i);
            if (end >= 0) {
                current.append(script, i, end);
                i = end;
            } else if (script.startsWith("--", i)) {
                end = script.indexOf('\n', i);
                i = end < 0 ? script.length() : end;
            } else if (script.startsWith("/*", i)) {
                end = script.indexOf("*/", i + 2);
                end = end < 0 ? script.length() : end + 2;
                if (script.startsWith("/*!", i) || script.startsWith("/*+", i)) current.append(script, i, end);
                else current.append(' ');          // or the words on both sides become one
                i = end;
            } else if (Character.isJavaIdentifierStart(c)) {
                end = wordEnd(script, i);
                String next = script.substring(i, end).toLowerCase(Locale.ROOT);
                if (i == 0 || script.charAt(i - 1) != '.') {
                    if (next.equals("begin") || next.equals("case") && !word.equals("end")) depth++;
                    else if (next.equals("end") && depth > 0 && !endsAnother(script, end)) depth--;
                }
                word = next;
                current.append(script, i, end);
                i = end;
            } else if (c == ';' && !(depth > 0 && routine(current))) {
                if (!current.toString().isBlank()) out.add(current.toString().strip());
                current.setLength(0);
                depth = 0;
                word = "";
                i++;
            } else {
                current.append(c);
                i++;
            }
        }
        if (!current.toString().isBlank()) out.add(current.toString().strip());
        return out;
    }

    private static int wordEnd(String text, int i) {
        while (i < text.length() && Character.isJavaIdentifierPart(text.charAt(i))) i++;
        return i;
    }

    /** {@code end if} and the like close what {@code begin} did not open. */
    private static boolean endsAnother(String script, int i) {
        while (i < script.length() && Character.isWhitespace(script.charAt(i))) i++;
        return Set.of("if", "loop", "while", "repeat").contains(script.substring(i, wordEnd(script, i)).toLowerCase(Locale.ROOT));
    }
}
