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
import java.util.stream.Stream;

/**
 * Deletes the compiled classes before compiling. Summer also reads templates, messages and the texts of the API description,
 * and Maven only watches {@code .java} files: without classes it compiles everything again, and a change to any of them takes
 * effect.
 */
@Mojo(name = "prepare", defaultPhase = LifecyclePhase.PROCESS_RESOURCES, threadSafe = true)
public class PrepareMojo extends AbstractMojo {
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Override
    public void execute() throws MojoExecutionException {
        Path classes = Path.of(project.getBuild().getOutputDirectory());
        try {
            clear(classes);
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
}
