package io.github.b077as.summer.maven;

import io.github.b077as.summer.core.DevMode;
import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Execute;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code mvn summer:dev}: starts the application, and builds and starts it again whenever something under {@code src/main} is
 * saved. Pages of summer-pages reload themselves. Ctrl+C ends it. After a change of the pom, start it again.
 */
@Mojo(name = "dev", requiresDependencyResolution = ResolutionScope.RUNTIME)
@Execute(phase = LifecyclePhase.COMPILE)
public class DevMojo extends AbstractMojo {
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    /** The class to start. Left out, it is the one with {@code @App}. */
    @Parameter(property = "summer.mainClass")
    private String mainClass;

    /** Arguments of the application, separated by spaces: {@code -Dsummer.args="--server.port=9000"}. */
    @Parameter(property = "summer.args", defaultValue = "")
    private String arguments;

    /** Options of its JVM, separated by spaces, for example to debug it. */
    @Parameter(property = "summer.jvmArgs", defaultValue = "")
    private String jvmArguments;

    @Override
    public void execute() throws MojoExecutionException {
        if (project.getPackaging().equals("pom")) return;
        try {
            Path classes = Path.of(project.getBuild().getOutputDirectory());
            if (mainClass == null && session.getProjects().size() > 1 && MainClass.in(classes).isEmpty()) return;    // a library of a larger build
            List<String> java = new ArrayList<>();
            java.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            java.addAll(words(jvmArguments));
            java.add("-Dpages.dev=true");
            java.add("-cp");
            java.add(String.join(File.pathSeparator, project.getRuntimeClasspathElements()));
            java.add(MainClass.of(classes, mainClass));
            java.addAll(words(arguments));
            DevMode.run(project.getBasedir().toPath(), maven(), java);
        } catch (DependencyResolutionRequiredException | IOException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static List<String> words(String text) {
        return text == null || text.isBlank() ? List.of() : List.of(text.strip().split("\\s+"));
    }

    /** The same Maven with the same options, compiling this project. */
    private List<String> maven() {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("maven.home"), "bin", windows ? "mvn.cmd" : "mvn").toString());
        command.add("-q");
        if (session.isOffline()) command.add("-o");
        File settings = session.getRequest().getUserSettingsFile();
        if (settings != null && Files.isRegularFile(settings.toPath())) command.addAll(List.of("-s", settings.getPath()));
        List<String> profiles = session.getRequest().getActiveProfiles();
        if (!profiles.isEmpty()) command.addAll(List.of("-P", String.join(",", profiles)));
        session.getUserProperties().forEach((key, value) -> {
            if (!key.toString().startsWith("summer.")) command.add("-D" + key + "=" + value);
        });
        command.addAll(List.of("-f", project.getFile().getPath(), "compile"));
        return command;
    }
}
