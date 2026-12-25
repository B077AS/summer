package io.github.b077as.summer.maven;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One jar with the application and everything it needs: {@code java -jar target/notes.jar}. Bound to {@code package}. */
@Mojo(name = "jar", defaultPhase = LifecyclePhase.PACKAGE, requiresDependencyResolution = ResolutionScope.RUNTIME, threadSafe = true)
public class JarMojo extends AbstractMojo {
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    /** The class to start. Left out, it is the one with {@code @App}. */
    @Parameter(property = "summer.mainClass")
    private String mainClass;

    /** The jar's name without {@code .jar}. */
    @Parameter(property = "summer.name", defaultValue = "${project.artifactId}")
    private String name;

    /** {@code target/notes/notes.jar} with the libraries untouched in {@code target/notes/lib}, instead of one jar. */
    @Parameter(property = "summer.libFolder", defaultValue = "false")
    private boolean libFolder;

    /** Files that several libraries have and that differ, where the first library's is the right one. */
    @Parameter
    private List<String> keepFirst = new ArrayList<>();

    /** More lines for the manifest, such as {@code Add-Opens}. */
    @Parameter
    private Map<String, String> manifest = new LinkedHashMap<>();

    @Parameter(property = "summer.jar.skip", defaultValue = "false")
    private boolean skip;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip || project.getPackaging().equals("pom")) return;
        Path classes = Path.of(project.getBuild().getOutputDirectory());
        Path target = Path.of(project.getBuild().getDirectory());
        try {
            Map<String, String> attributes = new LinkedHashMap<>();
            attributes.put("Implementation-Title", project.getArtifactId());
            attributes.put("Implementation-Version", project.getVersion());
            attributes.putAll(manifest);
            JarBuilder jar = new JarBuilder(classes, libraries(), MainClass.of(classes, mainClass), attributes, new HashSet<>(keepFirst), getLog()::info, getLog()::warn);
            Path made;
            if (libFolder) {
                jar.withLibFolder(target.resolve(name), name);
                made = target.resolve(name).resolve(name + ".jar");
            } else {
                made = target.resolve(name + ".jar");
                jar.merged(made);
            }
            getLog().info("java -jar " + shown(made) + "  (" + (Files.size(made) + 1023) / 1024 + " KB)");
        } catch (JarBuilder.Conflict e) {
            throw new MojoFailureException(e.getMessage());
        } catch (IOException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    private String shown(Path made) {
        Path base = project.getBasedir().toPath();
        return made.startsWith(base) ? base.relativize(made).toString() : made.toString();
    }

    private List<JarBuilder.Library> libraries() {
        List<JarBuilder.Library> libraries = new ArrayList<>();
        for (Artifact a : project.getArtifacts()) {
            if (!a.getArtifactHandler().isAddedToClasspath()) continue;
            String classifier = a.hasClassifier() ? ":" + a.getClassifier() : "";
            libraries.add(new JarBuilder.Library(a.getGroupId() + ":" + a.getArtifactId() + classifier, a.getFile().toPath()));
        }
        return libraries;
    }
}
