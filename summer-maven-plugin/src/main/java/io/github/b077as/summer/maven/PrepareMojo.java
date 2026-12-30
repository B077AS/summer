package io.github.b077as.summer.maven;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Deletes the compiled classes before compiling, and the copies of change files that are gone. Summer also reads templates,
 * messages and the texts of the API description,
 * and Maven only watches {@code .java} files: without classes it compiles everything again, and a change to any of them takes
 * effect.
 */
@Mojo(name = "prepare", defaultPhase = LifecyclePhase.PROCESS_RESOURCES, threadSafe = true)
public class PrepareMojo extends AbstractMojo {
    static final Pattern CHANGE_FILE = Pattern.compile("db/([^/]+/)?changes/[^/]+\\.sql");

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Override
    public void execute() throws MojoExecutionException {
        Path classes = Path.of(project.getBuild().getOutputDirectory());
        try {
            clear(classes);
            forget(classes, project.getResources().stream().map(r -> new Source(Path.of(r.getDirectory()), r.getTargetPath())).toList());
        } catch (IOException e) {
            throw new MojoExecutionException("cannot delete the classes in " + classes, e);
        }
    }

    /** All of them: when only the generated ones are missing, the compiler plugin does not notice (3.15 and later). */
    static void clear(Path classes) throws IOException {
        if (!Files.isDirectory(classes)) return;
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) Files.delete(file);
        }
    }

    /** A folder of the project's resources: where it is, and where in the output its files go, or null for the top. */
    record Source(Path directory, String target) { }

    /**
     * Maven copies resources and never takes one away again, so a change file that was deleted or renamed would stay in the
     * output, and run. Those that no folder of resources has any more are deleted.
     */
    static void forget(Path classes, List<Source> sources) throws IOException {
        Path db = classes.resolve("db");
        if (!Files.isDirectory(db)) return;
        List<Path> copied;
        try (Stream<Path> files = Files.walk(db)) {
            copied = files.filter(Files::isRegularFile).toList();
        }
        for (Path file : copied) {
            String name = classes.relativize(file).toString().replace('\\', '/');
            if (!CHANGE_FILE.matcher(name).matches()) continue;
            boolean there = sources.stream().anyMatch(s -> {
                if (s.target() == null) return Files.isRegularFile(s.directory().resolve(name));
                String under = s.target().replace('\\', '/') + "/";
                return name.startsWith(under) && Files.isRegularFile(s.directory().resolve(name.substring(under.length())));
            });
            if (!there) Files.delete(file);
        }
    }
}
