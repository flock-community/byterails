package community.flock.byterails.maven;

import community.flock.byterails.ByterailsRunner;
import community.flock.byterails.model.ConfigException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the compiled classes of the module against the rules file: {@code byterails.kts}, a Kotlin
 * script, or {@code byterails.dsl}, the same language as a declarative file.
 *
 * <p>Bound to {@code verify} by default. Every module of a multi-module build checks its own
 * classes against the rules file in the multi-module root, so nothing needs to be aggregated. A
 * Maven module that names a byterails {@code module} is checked against the root file plus the
 * rules files of every module in the reactor, which this goal finds through the other modules'
 * plugin configuration.
 *
 * <p>It also writes the schema of {@code byterails.dsl}, as the {@code schema} goal does.
 */
@Mojo(name = "check", defaultPhase = LifecyclePhase.VERIFY, threadSafe = true)
public class CheckMojo extends AbstractMojo {

    static final String PLUGIN_KEY = "community.flock.byterails:byterails-maven-plugin";

    /** How a Maven build turns verbose output on, named in the lines that say what was left out. */
    static final String VERBOSE_SWITCH = "-Dbyterails.verbose=true";

    /** The Kotlin script, in which a rules file can be programmed. */
    static final String SCRIPT_FILE = "byterails.kts";

    /** The declarative file: the same language without the programming. */
    static final String DECLARATIVE_FILE = "byterails.dsl";

    static final String ISSUES = "https://github.com/flock-community/byterails/issues";

    /** How the core starts a warning, which is logged at the warn level. */
    static final String WARNING = "byterails: warning:";

    /**
     * The rules file: a Kotlin script, or a declarative file when its name ends in {@code .dsl}. Defaults to
     * {@code byterails.kts} in the multi-module root directory, or {@code byterails.dsl} when that is the one there.
     */
    @Parameter(property = "byterails.rulesFile")
    private File rulesFile;

    /** The compiled main classes of this module. */
    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
    private File classesDirectory;

    /**
     * A package every declaration in the rules file is relative to, for example {@code com.acme}.
     * A rule prefix is prefixed too when it points into the declared package tree.
     */
    @Parameter(property = "byterails.basePackage")
    private String basePackage;

    /**
     * The slices of the application: package names relative to the base package. The rules file's
     * {@code slice { }} block is applied to each of them. As a property: {@code -Dbyterails.slices=orders,customers}.
     * On a module, the slices lie under the module and its own rules file's slice block applies to them.
     */
    @Parameter(property = "byterails.slices")
    private List<String> slices;

    /**
     * Where the packages of the slices lie. {@code {slice}.{pkg}}, the default: a slice is a package under
     * the base package and the packages of the {@code slice { }} block lie in it, {@code com.acme.orders.domain}.
     * {@code {pkg}.{slice}}: the packages of the block lie under the base package and every slice lies in each
     * of them, {@code com.acme.domain.orders}. The rules file's {@code slice { }} block reads the same in both.
     * On a module, it places the module's slices.
     */
    @Parameter(property = "byterails.slicePattern")
    private String slicePattern;

    /**
     * Base rule sets, by id: what a language gives every class. {@code java} allows the Java standard
     * library, {@code kotlin} the Kotlin one and the Java one it compiles to. Base rules apply to every
     * package, an isolated one included. On the root they reach the whole build; on a module they apply
     * under the module.
     */
    @Parameter(property = "byterails.baseRules")
    private List<String> baseRules;

    /**
     * Default rule sets, by id: templates for an architecture, applied on top of the rules file or
     * instead of it. {@code hexagonal} keeps a {@code domain} package free of external dependencies, and
     * {@code hexagonalSpring} declares the hexagonal layout of a sliced Spring Boot service.
     * On a module, the sets apply under the module.
     */
    @Parameter(property = "byterails.defaultRules")
    private List<String> defaultRules;

    /**
     * The byterails module this Maven module is: a package relative to the base package, for example
     * {@code orders}, that this module's classes must live in and no other module may put classes in.
     * The module's own rules file, see {@code moduleRulesFile}, declares what lies under it. Unset by
     * default: the module is then checked against the root rules file alone.
     */
    @Parameter(property = "byterails.module")
    private String module;

    /**
     * The rules file of this byterails module, relative to the module. Defaults to {@code byterails.kts}
     * or {@code byterails.dsl} in the module's directory and may be absent. Ignored without {@code module}.
     */
    @Parameter(property = "byterails.moduleRulesFile")
    private File moduleRulesFile;

    /** When true, violations are printed and the build stays green. */
    @Parameter(property = "byterails.reportOnly", defaultValue = "false")
    private boolean reportOnly;

    /** Skips the check entirely. */
    @Parameter(property = "byterails.skip", defaultValue = "false")
    private boolean skip;

    /**
     * When true, the check also prints every reference on a line of its own, with the fully qualified names
     * and the JVM descriptor as they stand in the class file, the settings of the run and the rules in effect
     * for every package with a violation. The same lines are logged at the debug level on every run, so
     * {@code -X} shows them too.
     */
    @Parameter(property = "byterails.verbose", defaultValue = "false")
    private boolean verbose;

    /** Where the JSON report is written. */
    @Parameter(defaultValue = "${project.build.directory}/byterails/violations.json")
    private File reportFile;

    /** Where compiled rules files are cached by content hash. */
    @Parameter(defaultValue = "${project.build.directory}/byterails/script-cache")
    private File scriptCacheDir;

    @Parameter(defaultValue = "${project.packaging}", readonly = true)
    private String packaging;

    @Parameter(defaultValue = "${project}", readonly = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true)
    private MavenSession session;

    @Parameter(defaultValue = "${maven.multiModuleProjectDirectory}", readonly = true)
    private File multiModuleProjectDirectory;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip) {
            getLog().info("byterails: skipped");
            return;
        }
        SchemaMojo.write(project, session, getLog());
        if ("pom".equals(packaging)) {
            getLog().debug("byterails: nothing to check in a pom module");
            return;
        }
        if (!classesDirectory.isDirectory()) {
            getLog().info("byterails: no compiled classes in " + fullPath(classesDirectory) + ", nothing to check");
            return;
        }
        if (rulesFile == null) rulesFile = defaultRulesFile(multiModuleProjectDirectory != null ? multiModuleProjectDirectory : project.getBasedir());
        if (moduleRulesFile == null) moduleRulesFile = defaultRulesFile(project.getBasedir());
        String currentModule = module == null || module.trim().isEmpty() ? null : module.trim();
        List<Map<String, Object>> modules = modules(currentModule);
        boolean hasDefaults = (defaultRules != null && !defaultRules.isEmpty()) || (baseRules != null && !baseRules.isEmpty());
        if (!rulesFile.isFile() && !hasDefaults && modules.isEmpty()) {
            throw new MojoFailureException("byterails: the rules file " + fullPath(rulesFile) + " does not exist and no baseRules or defaultRules are set; add the file or set <baseRules> or <defaultRules>");
        }
        if (currentModule == null && moduleRulesFile != null && moduleRulesFile.isFile() && !sameFile(moduleRulesFile, rulesFile)) {
            throw new MojoFailureException("byterails: " + fullPath(moduleRulesFile) + " is a module rules file, but the module sets no <module> name");
        }
        File rules = rulesFile.isFile() ? rulesFile : null;
        // On a module, its own slices, base rules and default rules apply under the module; the root file gets the root project's.
        List<String> rootSlices = slices;
        String rootSlicePattern = slicePattern;
        List<String> rootDefaultRules = defaultRules;
        List<String> rootBaseRules = baseRules;
        if (currentModule != null) {
            MavenProject root = rootProject();
            boolean rootIsThisModule = root == project || sameFile(root.getBasedir(), project.getBasedir());
            Xpp3Dom rootConfiguration = rootIsThisModule ? null : configurationOf(root);
            rootSlices = list(rootConfiguration, "slices");
            rootSlicePattern = value(rootConfiguration, "slicePattern");
            rootDefaultRules = list(rootConfiguration, "defaultRules");
            rootBaseRules = list(rootConfiguration, "baseRules");
        }

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(CheckMojo.class.getClassLoader());
        int violations;
        // The lines are held until the run is over: only then is it known whether they explain a failure.
        List<String[]> lines = new ArrayList<>();
        try {
            Map<String, Object> options = new LinkedHashMap<>();
            options.put(ByterailsRunner.VERBOSE_SWITCH, VERBOSE_SWITCH);
            options.put(ByterailsRunner.VERBOSE, verbose);
            options.put(ByterailsRunner.SOURCE_DIRS, sourceDirs());
            options.put(ByterailsRunner.BASE_RULES, rootBaseRules == null ? List.of() : new ArrayList<>(rootBaseRules));
            options.put(ByterailsRunner.SLICE_PATTERN, rootSlicePattern);
            options.put(ByterailsRunner.ALL_CLASSES, checkingProjects() <= 1);
            violations = ByterailsRunner.run(
                    rules, List.of(classesDirectory), reportFile, scriptCacheDir, basePackage, rootSlices, rootDefaultRules,
                    multiModuleProjectDirectory, currentModule, modules, options,
                    line -> lines.add(new String[] {null, line}),
                    line -> lines.add(new String[] {"detail", line}));
        } catch (ConfigException e) {
            print(lines, true);
            throw new MojoFailureException(e.getMessage(), e);
        } catch (RuntimeException e) {
            print(lines, true);
            // A bug or an unreadable class file: the trace goes where the verbose lines go.
            StringWriter trace = new StringWriter();
            e.printStackTrace(new PrintWriter(trace));
            if (verbose) getLog().info(trace.toString()); else getLog().debug(trace.toString());
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            throw new MojoExecutionException("byterails: internal error: " + message + "; run with -e or " + VERBOSE_SWITCH
                    + " for the stack trace, and please report it at " + ISSUES, e);
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }

        boolean failing = violations > 0 && !reportOnly;
        print(lines, failing);
        if (failing) {
            String noun = violations == 1 ? "violation" : "violations";
            throw new MojoFailureException("byterails: " + violations + " " + noun + ", listed above; every reference is in " + fullPath(reportFile)
                    + " and in the output of " + VERBOSE_SWITCH);
        }
    }

    /**
     * Logs the lines of the run. The violations go to the error level when they fail the build, so the
     * cause stands with the failure whatever the log level; the verbose lines stay at the debug level
     * unless they were asked for.
     */
    private void print(List<String[]> lines, boolean failing) {
        for (String[] entry : lines) {
            boolean detail = entry[0] != null;
            if (detail && !verbose) getLog().debug(entry[1]);
            else if (!detail && entry[1].startsWith(WARNING)) getLog().warn(entry[1]);
            else if (failing) getLog().error(entry[1]);
            else getLog().info(entry[1]);
        }
        lines.clear();
    }

    /**
     * The rules file a directory holds when the build names none: {@code byterails.dsl} when that is the one
     * there, otherwise {@code byterails.kts}, which may be absent. Both in one directory is an error, as
     * nothing says which of them holds the rules.
     */
    static File defaultRulesFile(File directory) throws MojoFailureException {
        File script = new File(directory, SCRIPT_FILE);
        File declarative = new File(directory, DECLARATIVE_FILE);
        if (script.isFile() && declarative.isFile()) {
            throw new MojoFailureException("byterails: " + fullPath(directory) + " holds both " + SCRIPT_FILE + " and " + DECLARATIVE_FILE
                    + "; keep one of them, or name the rules file in <rulesFile> or <moduleRulesFile>");
        }
        return declarative.isFile() ? declarative : script;
    }

    /** A file as a console turns it into a link: its full path. */
    private static String fullPath(File file) {
        return file.toPath().toAbsolutePath().normalize().toString();
    }

    /** Where the sources of this module's classes lie, so a violation names its source file by full path and stands at its import. */
    private List<File> sourceDirs() {
        List<File> result = new ArrayList<>();
        if (project == null) return result;
        if (project.getCompileSourceRoots() != null) {
            for (String root : project.getCompileSourceRoots()) result.add(new File(root));
        }
        for (String conventional : new String[] {"src/main/java", "src/main/kotlin"}) {
            File dir = new File(project.getBasedir(), conventional);
            if (!result.contains(dir)) result.add(dir);
        }
        return result;
    }

    /**
     * Every byterails module in the reactor, read from each Maven module's configuration of this plugin,
     * with this module's own settings taken from the parameters so that properties apply to it. Runs
     * that select part of the reactor still see every module, because the whole reactor is loaded.
     */
    private List<Map<String, Object>> modules(String currentModule) throws MojoFailureException {
        List<Map<String, Object>> result = new ArrayList<>();
        boolean currentSeen = false;
        for (MavenProject candidate : reactor()) {
            if (candidate == project || sameFile(candidate.getBasedir(), project.getBasedir())) {
                if (currentModule != null && !currentSeen) {
                    result.add(module(currentModule, moduleRulesFile, slices, slicePattern, defaultRules, baseRules));
                    currentSeen = true;
                }
                continue;
            }
            Xpp3Dom configuration = configurationOf(candidate);
            String name = value(configuration, "module");
            if (name == null || name.trim().isEmpty()) continue;
            String file = value(configuration, "moduleRulesFile");
            File rules = file == null ? defaultRulesFile(candidate.getBasedir()) : new File(file);
            result.add(module(name.trim(), rules, list(configuration, "slices"), value(configuration, "slicePattern"),
                    list(configuration, "defaultRules"), list(configuration, "baseRules")));
        }
        if (currentModule != null && !currentSeen) {
            result.add(module(currentModule, moduleRulesFile, slices, slicePattern, defaultRules, baseRules));
        }
        return result;
    }

    private static Map<String, Object> module(
            String name, File rulesFile, List<String> slices, String slicePattern, List<String> defaultRules, List<String> baseRules) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("name", name);
        spec.put("rulesFile", rulesFile != null && rulesFile.isFile() ? rulesFile : null);
        spec.put("slices", slices == null ? List.of() : new ArrayList<>(slices));
        spec.put("defaultRules", defaultRules == null ? List.of() : new ArrayList<>(defaultRules));
        spec.put("baseRules", baseRules == null ? List.of() : new ArrayList<>(baseRules));
        spec.put(ByterailsRunner.SLICE_PATTERN, slicePattern);
        return spec;
    }

    /**
     * How many Maven modules of the reactor check classes against the rules files: those that use this
     * plugin and are no {@code pom} module. With one, its classes are every class the rules are checked
     * against, so an allow none of them uses is reported as unused wherever it stands.
     */
    private int checkingProjects() {
        int count = 0;
        for (MavenProject candidate : reactor()) {
            if (candidate.getPlugin(PLUGIN_KEY) != null && !"pom".equals(candidate.getPackaging())) count++;
        }
        return count;
    }

    private List<MavenProject> reactor() {
        if (session == null) return List.of(project);
        List<MavenProject> all = session.getAllProjects();
        if (all == null || all.isEmpty()) all = session.getProjects();
        return all == null ? List.of(project) : all;
    }

    /** The project in the multi-module root directory, whose configuration holds the root settings. */
    private MavenProject rootProject() {
        for (MavenProject candidate : reactor()) {
            if (multiModuleProjectDirectory != null && sameFile(candidate.getBasedir(), multiModuleProjectDirectory)) return candidate;
        }
        return session != null && session.getTopLevelProject() != null ? session.getTopLevelProject() : project;
    }

    /** This plugin's configuration in a project's effective POM: the plugin level, then each execution over it. */
    static Xpp3Dom configurationOf(MavenProject candidate) {
        Plugin plugin = candidate.getPlugin(PLUGIN_KEY);
        if (plugin == null) return null;
        Xpp3Dom merged = plugin.getConfiguration() instanceof Xpp3Dom ? new Xpp3Dom((Xpp3Dom) plugin.getConfiguration()) : new Xpp3Dom("configuration");
        for (PluginExecution execution : plugin.getExecutions()) {
            if (execution.getConfiguration() instanceof Xpp3Dom) {
                merged = Xpp3Dom.mergeXpp3Dom(new Xpp3Dom((Xpp3Dom) execution.getConfiguration()), merged);
            }
        }
        return merged;
    }

    static String value(Xpp3Dom configuration, String name) {
        if (configuration == null) return null;
        Xpp3Dom child = configuration.getChild(name);
        return child == null || child.getValue() == null ? null : child.getValue().trim();
    }

    /** A list parameter as {@code <slices><slice>a</slice></slices>} or as the comma-separated text {@code <slices>a,b</slices>}. */
    static List<String> list(Xpp3Dom configuration, String name) {
        List<String> result = new ArrayList<>();
        if (configuration == null) return result;
        Xpp3Dom child = configuration.getChild(name);
        if (child == null) return result;
        if (child.getChildCount() == 0) {
            if (child.getValue() != null && !child.getValue().trim().isEmpty()) {
                result.addAll(Arrays.asList(child.getValue().split(",")));
            }
        } else {
            for (Xpp3Dom item : child.getChildren()) {
                if (item.getValue() != null) result.add(item.getValue().trim());
            }
        }
        return result;
    }

    private static boolean sameFile(File a, File b) {
        if (a == null || b == null) return false;
        try {
            return a.getCanonicalFile().equals(b.getCanonicalFile());
        } catch (IOException e) {
            return a.getAbsoluteFile().equals(b.getAbsoluteFile());
        }
    }
}
