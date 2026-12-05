package community.flock.byterails.maven;

import community.flock.byterails.ByterailsRunner;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Writes the schema of {@code byterails.dsl}: its keywords and where each of them stands, as
 * {@code target/dsl/byterails.json}. The language server of flock-community/dsl-lang looks for it there,
 * and checks and completes a {@code byterails.dsl} in an editor with it, so the project needs no schema
 * of its own. The rule sets among the plugin's dependencies are keywords of it too.
 *
 * <p>The schema is written in this module and in the root of the build, where the rules files are.
 * The {@code check} goal writes it as well; this goal is for a build that has not checked yet:
 * {@code mvn byterails:schema}.
 */
@Mojo(name = "schema", defaultPhase = LifecyclePhase.INITIALIZE, threadSafe = true)
public class SchemaMojo extends AbstractMojo {

    /** The folder of the build directory that the language server reads the schemas of a project from. */
    static final String SCHEMA_DIRECTORY = "dsl";

    @Parameter(defaultValue = "${project}", readonly = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true)
    private MavenSession session;

    /** Skips the goal. */
    @Parameter(property = "byterails.skip", defaultValue = "false")
    private boolean skip;

    @Override
    public void execute() {
        if (!skip) write(project, session, getLog());
    }

    /**
     * Writes the schema in the build directory of {@code project} and in that of the root of the build.
     * A schema that cannot be written is no reason to fail a build: the editor then does without.
     */
    static void write(MavenProject project, MavenSession session, Log log) {
        Set<File> directories = new LinkedHashSet<>();
        directories.add(new File(project.getBuild().getDirectory()));
        MavenProject root = session == null ? null : session.getTopLevelProject();
        if (root != null && root.getBuild() != null) directories.add(new File(root.getBuild().getDirectory()));
        byte[] schema;
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(SchemaMojo.class.getClassLoader());
        try {
            schema = ByterailsRunner.schema().getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            log.debug("byterails: the schema of byterails.dsl is not written: " + e);
            return;
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
        for (File directory : directories) {
            File file = new File(new File(directory, SCHEMA_DIRECTORY), ByterailsRunner.SCHEMA_FILE);
            try {
                // An editor reads the file again when it changes, so it is left alone when it says the same
                if (file.isFile() && Arrays.equals(Files.readAllBytes(file.toPath()), schema)) continue;
                Files.createDirectories(file.getParentFile().toPath());
                Files.write(file.toPath(), schema);
                log.debug("byterails: wrote the schema of byterails.dsl to " + file);
            } catch (IOException e) {
                log.debug("byterails: the schema of byterails.dsl is not written to " + file + ": " + e);
            }
        }
    }
}
