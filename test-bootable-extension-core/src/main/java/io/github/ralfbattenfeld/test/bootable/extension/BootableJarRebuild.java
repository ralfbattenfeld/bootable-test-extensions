package io.github.ralfbattenfeld.test.bootable.extension;

import org.apache.maven.plugin.MojoExecutionException;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Detects a stale bootable JAR and rebuilds the harness module of the JAR before the runner starts it.
 * <p>
 * In a full {@code mvn verify} reactor run the bootable JAR can never be out of sync - the {@code package} phase of the
 * harness module always precedes the failsafe tests - so the staleness only bites on IDE test runs and on partial
 * invocations ({@code -pl} without {@code -am}, a single module) against a stale {@code target/}. The check runs on
 * request only: the system property {@code bootable.rebuild=true} enables it for every server of the JVM, or a single
 * test class opts in with {@code @BootableExtension(rebuild = true)}.
 * <p>
 * The JAR is called stale when it does not exist, or when any input of its module - the module {@code pom.xml}, the
 * {@code src/main} sources and resources of the harness - is newer than the JAR itself. The rebuild forks
 * {@code mvn package -DskipTests} with the module directory (the parent of the {@code target} directory the JAR lives
 * in) as the working directory, falling back to the Maven wrapper {@code ./mvnw} when no {@code mvn} is on the PATH.
 * The forked build runs with {@code bootable.rebuild.inProgress=true} so a nested check can never fork another build,
 * and it runs at most once per JAR per JVM. A JAR whose directory carries no {@code pom.xml} (a prebuilt server from
 * elsewhere) is skipped with a warning; a failing rebuild fails the test with the tail of the build output.
 */
final class BootableJarRebuild {

    /** {@code -Dbootable.rebuild=true} enables the staleness check for every bootable JAR the JVM starts. */
    static final String REBUILD_PROPERTY = "bootable.rebuild";

    /** Set on the forked rebuild build, so a build triggered by the check can never trigger another check. */
    static final String IN_PROGRESS_PROPERTY = "bootable.rebuild.inProgress";

    /** Overrides the Maven command of the rebuild, e.g. {@code -Dbootable.rebuild.executable=mvnd}. */
    static final String EXECUTABLE_PROPERTY = "bootable.rebuild.executable";

    /** Seconds the test waits for the rebuild before it gives up; {@value #DEFAULT_TIMEOUT_SECONDS} by default. */
    static final String TIMEOUT_PROPERTY = "bootable.rebuild.timeout";

    private static final long DEFAULT_TIMEOUT_SECONDS = 600L;

    /** The tail of the output of a failing rebuild that the failure message of the test carries. */
    private static final int FAILURE_TAIL_LINES = 100;

    private static final Logger _LOGGER = Logger.getAnonymousLogger();

    /**
     * The absolute JAR paths whose staleness has already been checked in this JVM. The check runs once per JAR, not per
     * test class: after a rebuild every following class sees a fresh JAR, and a class that found the JAR fresh must not
     * repeat the walk on behalf of a class that opted in later.
     */
    private static final Set<String> _CHECKED = ConcurrentHashMap.newKeySet();

    private BootableJarRebuild() {
    }

    /**
     * Rebuilds the bootable JAR when the check is requested and the JAR is stale; a no-op when the check is not
     * requested, when a rebuild is already in progress in this JVM (the forked build carries
     * {@value #IN_PROGRESS_PROPERTY}), when the JAR was already checked, or when the JAR is not a module product.
     *
     * @param bootableJar
     *            the {@code bootableJar} of the annotation / config, relative to the working directory of the test
     * @param requestedByAnnotation
     *            the {@code rebuild} attribute of the annotation / config
     */
    static void rebuildIfRequested(final String bootableJar, final boolean requestedByAnnotation)
            throws IOException, InterruptedException, MojoExecutionException {
        if (!requestedByAnnotation && !Boolean.parseBoolean(System.getProperty(REBUILD_PROPERTY))) {
            return;
        }
        if (bootableJar == null || bootableJar.isEmpty()) {
            return;
        }
        if (Boolean.getBoolean(IN_PROGRESS_PROPERTY)) {
            _LOGGER.info("Rebuild check skipped: a rebuild is already in progress in this JVM.");
            return;
        }
        final Path jar = Paths.get(bootableJar).toAbsolutePath();
        if (!_CHECKED.add(jar.toString())) {
            return;
        }
        final Path moduleDir = moduleDirOf(jar);
        if (moduleDir == null) {
            _LOGGER.warning("Rebuild requested, but " + jar
                    + " does not live in a module (no pom.xml next to its target directory): not rebuilt.");
            return;
        }
        if (Files.isRegularFile(jar) && !isStale(jar, moduleDir)) {
            _LOGGER.info("Bootable JAR is up to date, not rebuilt: " + jar);
            return;
        }
        _LOGGER.info((Files.isRegularFile(jar) ? "Bootable JAR is stale, rebuilding: "
                : "Bootable JAR is missing, rebuilding: ") + jar);
        rebuild(jar, moduleDir);
    }

    /**
     * The module directory of the JAR - the parent of the {@code target} directory the JAR lives in - when that
     * directory carries a {@code pom.xml}, {@code null} otherwise: a JAR built outside a Maven module (a prebuilt
     * server from elsewhere) has no build the check could trigger.
     */
    private static Path moduleDirOf(final Path jar) {
        final Path targetDir = jar.getParent();
        if (targetDir == null) {
            return null;
        }
        final Path moduleDir = targetDir.getParent();
        if (moduleDir == null || !Files.isRegularFile(moduleDir.resolve("pom.xml"))) {
            return null;
        }
        return moduleDir;
    }

    /**
     * The JAR is stale when any input of its module is newer than the JAR: the module {@code pom.xml} (it carries the
     * layers and the bootable-jar configuration of the harness) and everything under {@code src/main} (the harness
     * sources, its web descriptor and the deployment inputs it assembles into the JAR).
     */
    static boolean isStale(final Path jar, final Path moduleDir) throws IOException {
        final long jarModified = Files.getLastModifiedTime(jar).toMillis();
        final long pomModified = newestModified(moduleDir.resolve("pom.xml"));
        final long sourcesModified = newestModified(moduleDir.resolve("src/main"));
        return Math.max(pomModified, sourcesModified) > jarModified;
    }

    /**
     * The newest modification time of a file or of every file below a directory; {@code Long.MIN_VALUE} when absent.
     */
    private static long newestModified(final Path fileOrDir) throws IOException {
        if (!Files.exists(fileOrDir)) {
            return Long.MIN_VALUE;
        }
        final long[] newest = { Long.MIN_VALUE };
        Files.walkFileTree(fileOrDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                newest[0] = Math.max(newest[0], attrs.lastModifiedTime().toMillis());
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs) {
                newest[0] = Math.max(newest[0], attrs.lastModifiedTime().toMillis());
                return FileVisitResult.CONTINUE;
            }
        });
        return newest[0];
    }

    /**
     * Forks {@code mvn package -DskipTests} in the module directory of the JAR. The child build carries
     * {@value #IN_PROGRESS_PROPERTY}=true, so no test of the child - and no nested check - can fork another build, and
     * it skips the tests because the test run that triggered the rebuild is the one that verifies them.
     */
    private static void rebuild(final Path jar, final Path moduleDir)
            throws IOException, InterruptedException, MojoExecutionException {
        final List<String> command = new ArrayList<>();
        command.add(executable(moduleDir));
        command.add("package");
        command.add("-DskipTests");
        command.add("-B");
        command.add("-D" + IN_PROGRESS_PROPERTY + "=true");
        _LOGGER.info("Running: " + String.join(" ", command) + " in " + moduleDir);
        final var process = new ProcessBuilder(command).directory(moduleDir.toFile()).redirectErrorStream(true).start();
        // read to the end first: the merged stream closes when the child exits, and the tail below needs the output
        // anyway
        final String output;
        try (var in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        final long timeoutSeconds = Long.getLong(TIMEOUT_PROPERTY, DEFAULT_TIMEOUT_SECONDS);
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new MojoExecutionException("The rebuild of " + jar + " did not finish within " + timeoutSeconds
                    + " seconds (" + TIMEOUT_PROPERTY + ") and was destroyed.");
        }
        if (process.exitValue() != 0) {
            throw new MojoExecutionException(
                    "The rebuild of " + jar + " failed with exit code " + process.exitValue() + ":\n" + tail(output));
        }
        _LOGGER.info("Rebuilt " + jar);
    }

    /**
     * The Maven command of the rebuild: the {@value #EXECUTABLE_PROPERTY} override when set (this is also the hook for
     * a faster build daemon), the {@code mvn} of the PATH when there is one, and the Maven wrapper of the module when
     * the PATH has no {@code mvn}.
     */
    private static String executable(final Path moduleDir) {
        final String override = System.getProperty(EXECUTABLE_PROPERTY);
        if (override != null && !override.isBlank()) {
            return override;
        }
        if (isOnPath()) {
            return "mvn";
        }
        final Path wrapper = moduleDir.resolve("mvnw");
        if (Files.isRegularFile(wrapper)) {
            return wrapper.toString();
        }
        return "mvn";
    }

    /** Whether a {@code mvn} (or, on Windows, {@code mvn.cmd}) exists in any directory of the PATH. */
    private static boolean isOnPath() {
        final String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        final boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        for (final String dir : path.split(File.pathSeparator)) {
            if (Files.isRegularFile(Paths.get(dir, windows ? "mvn.cmd" : "mvn"))) {
                return true;
            }
        }
        return false;
    }

    /** The last {@value #FAILURE_TAIL_LINES} lines of the output of a failing build - enough to see the error. */
    private static String tail(final String output) {
        final String[] lines = output.split("\n");
        final int from = Math.max(0, lines.length - FAILURE_TAIL_LINES);
        return String.join("\n", Arrays.copyOfRange(lines, from, lines.length));
    }

    /** Forgets the checked JARs, so a test can run the check again for the same JAR. */
    static void clearCheckedJars() {
        _CHECKED.clear();
    }

}
