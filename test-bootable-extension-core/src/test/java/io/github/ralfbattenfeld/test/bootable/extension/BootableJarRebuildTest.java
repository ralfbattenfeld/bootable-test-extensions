package io.github.ralfbattenfeld.test.bootable.extension;

import org.apache.maven.plugin.MojoExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rebuild-on-request behavior of {@link BootableJarRebuild}, against a fake Maven executable: the tests build a
 * throw-away harness module in a temp directory, set the modification times of its inputs and its JAR to a defined
 * order, and point {@code bootable.rebuild.executable} at a shell script that records its arguments and succeeds (or
 * fails) on command - so the tests see exactly when the check fires, what the forked build receives and what stays
 * silent, without ever running a real Maven build.
 */
public class BootableJarRebuildTest {

    @TempDir
    Path moduleDir;

    /**
     * The script appends one "call" line per run and one line per argument: existence tells whether it ran, the line
     * counts tell how often.
     */
    private Path callFile;

    private Path argsFile;

    @BeforeEach
    void clearState() {
        BootableJarRebuild.clearCheckedJars();
        System.clearProperty(BootableJarRebuild.REBUILD_PROPERTY);
        System.clearProperty(BootableJarRebuild.IN_PROGRESS_PROPERTY);
        System.clearProperty(BootableJarRebuild.EXECUTABLE_PROPERTY);
        System.clearProperty(BootableJarRebuild.TIMEOUT_PROPERTY);
    }

    @AfterEach
    void restoreState() {
        BootableJarRebuild.clearCheckedJars();
        System.clearProperty(BootableJarRebuild.REBUILD_PROPERTY);
        System.clearProperty(BootableJarRebuild.IN_PROGRESS_PROPERTY);
        System.clearProperty(BootableJarRebuild.EXECUTABLE_PROPERTY);
        System.clearProperty(BootableJarRebuild.TIMEOUT_PROPERTY);
    }

    @Test
    void disabledByDefaultDoesNothingEvenWhenStale() throws Exception {
        final var jar = createModuleWithStaleJar();
        fakeMaven(0);

        BootableJarRebuild.rebuildIfRequested(jar.toString(), false);

        assertFalse(Files.exists(callFile),
                "the check must stay silent when neither the attribute nor the property asks for it");
    }

    @Test
    void annotationOptInRebuildsAStaleJar() throws Exception {
        final var jar = createModuleWithStaleJar();
        fakeMaven(0);

        BootableJarRebuild.rebuildIfRequested(jar.toString(), true);

        assertTrue(Files.exists(callFile), "a stale JAR must be rebuilt when the annotation opts in");
        // the forked build must carry the goal, the test skip and the recursion guard
        final var args = Files.readAllLines(argsFile);
        assertEquals(List.of("package", "-DskipTests", "-B", "-Dbootable.rebuild.inProgress=true"), args);
    }

    @Test
    void systemPropertyEnablesTheCheckWithoutTheAnnotation() throws Exception {
        final var jar = createModuleWithStaleJar();
        fakeMaven(0);
        System.setProperty(BootableJarRebuild.REBUILD_PROPERTY, "true");

        BootableJarRebuild.rebuildIfRequested(jar.toString(), false);

        assertTrue(Files.exists(callFile), "bootable.rebuild=true must enable the check for every JAR");
    }

    @Test
    void freshJarIsNotRebuilt() throws Exception {
        final var jar = createModule(freshJarOffset());
        fakeMaven(0);

        BootableJarRebuild.rebuildIfRequested(jar.toString(), true);

        assertFalse(Files.exists(callFile), "a JAR newer than every input must not trigger a rebuild");
    }

    @Test
    void missingJarIsRebuilt() throws Exception {
        createModule(-1); // no JAR is written
        fakeMaven(0);

        BootableJarRebuild.rebuildIfRequested(moduleDir.resolve("target/harness-bootable.jar").toString(), true);

        assertTrue(Files.exists(callFile), "a missing JAR counts as stale and must be rebuilt");
    }

    @Test
    void jarOutsideAModuleIsSkippedWithAWarning() throws Exception {
        // a prebuilt server from elsewhere: a target directory without a pom.xml next to it
        final var jar = Files.createDirectories(moduleDir.resolve("elsewhere/target")).resolve("server-bootable.jar");
        fakeMaven(0);

        assertDoesNotThrow(() -> BootableJarRebuild.rebuildIfRequested(jar.toString(), true));

        assertFalse(Files.exists(callFile), "a JAR that is not a module product has no build the check could trigger");
    }

    @Test
    void theCheckRunsOncePerJarPerJvm() throws Exception {
        final var jar = createModuleWithStaleJar();
        fakeMaven(0);

        BootableJarRebuild.rebuildIfRequested(jar.toString(), true);
        BootableJarRebuild.rebuildIfRequested(jar.toString(), true);

        assertTrue(Files.exists(callFile), "the first call must rebuild");
        assertEquals(1, countScriptCalls(), "the second class of the same JVM must not rebuild again");
    }

    @Test
    void rebuildInProgressGuardKeepsTheCheckQuiet() throws Exception {
        final var jar = createModuleWithStaleJar();
        fakeMaven(0);
        System.setProperty(BootableJarRebuild.IN_PROGRESS_PROPERTY, "true");

        BootableJarRebuild.rebuildIfRequested(jar.toString(), true);

        assertFalse(Files.exists(callFile), "a JVM inside a rebuild must never fork another build");
    }

    @Test
    void failingRebuildFailsTheTestWithTheOutputTail() throws Exception {
        final var jar = createModuleWithStaleJar();
        fakeMaven(3);

        final var failure = assertThrows(MojoExecutionException.class,
                () -> BootableJarRebuild.rebuildIfRequested(jar.toString(), true));

        assertTrue(failure.getMessage().contains("exit code 3"),
                "the failure must carry the exit code: " + failure.getMessage());
        assertTrue(failure.getMessage().contains("fake-maven error"),
                "the failure must carry the tail of the output: " + failure.getMessage());
    }

    /** A harness module whose inputs are newer than its JAR: the JAR is stale. */
    private Path createModuleWithStaleJar() throws IOException {
        return createModule(staleJarOffset());
    }

    /**
     * The throw-away module: a POM, a {@code src/main} tree and, unless {@code jarAgeMillis} is negative, a JAR whose
     * modification time is {@code jarAgeMillis} milliseconds older than the inputs.
     */
    private Path createModule(final long jarAgeMillis) throws IOException {
        final long now = System.currentTimeMillis();
        Files.createDirectories(moduleDir.resolve("target"));
        Files.writeString(moduleDir.resolve("pom.xml"), "<project/>");
        Files.createDirectories(moduleDir.resolve("src/main/webapp/WEB-INF"));
        Files.writeString(moduleDir.resolve("src/main/webapp/WEB-INF/web.xml"), "<web-app/>");
        Files.setLastModifiedTime(moduleDir.resolve("pom.xml"), FileTime.fromMillis(now - 120_000));
        Files.setLastModifiedTime(moduleDir.resolve("src/main"), FileTime.fromMillis(now - 120_000));
        Files.setLastModifiedTime(moduleDir.resolve("src/main/webapp"), FileTime.fromMillis(now - 120_000));
        Files.setLastModifiedTime(moduleDir.resolve("src/main/webapp/WEB-INF"), FileTime.fromMillis(now - 120_000));
        Files.setLastModifiedTime(moduleDir.resolve("src/main/webapp/WEB-INF/web.xml"),
                FileTime.fromMillis(now - 60_000));
        final Path jar = moduleDir.resolve("target/harness-bootable.jar");
        if (jarAgeMillis >= 0) {
            Files.writeString(jar, "fake jar");
            Files.setLastModifiedTime(jar, FileTime.fromMillis(now - jarAgeMillis));
        }
        return jar;
    }

    /** The JAR is written 120 s back, so it is older than every input (the newest input is 60 s back): stale. */
    private long staleJarOffset() {
        return 120_000;
    }

    /** The JAR is written with the current time, so it is newer than every input: fresh. */
    private long freshJarOffset() {
        return 0;
    }

    /** A fake Maven that succeeds: records its arguments, prints a line, exits 0. */
    private Path fakeMaven(final int exitCode) throws IOException {
        final Path script = fakeMavenScript(exitCode);
        System.setProperty(BootableJarRebuild.EXECUTABLE_PROPERTY, script.toString());
        return script;
    }

    /**
     * The fake Maven script of the temp directory: appends one line per argument to the args file, prints a line (an
     * error line on a non-zero exit, so the failure tests can assert on the output tail) and exits with the given code.
     * The process-spawning tests need a POSIX shell, hence the assumption.
     */
    private Path fakeMavenScript(final int exitCode) throws IOException {
        Assumptions.assumeTrue(!isWindows(), "the fake Maven is a POSIX shell script");
        callFile = moduleDir.resolve("fake-maven-calls.txt");
        argsFile = moduleDir.resolve("maven-args.txt");
        final Path script = moduleDir.resolve("fake-maven.sh");
        // plain concatenation, no format string: the script itself contains printf specifiers that must stay literal
        Files.writeString(script,
                String.join("\n", "#!/bin/sh", "echo call >> " + callFile, "printf '%s\\n' \"$@\" >> " + argsFile,
                        "[ " + exitCode + " -eq 0 ] || echo \"fake-maven error: build failed\"", "exit " + exitCode,
                        ""));
        assertTrue(script.toFile().setExecutable(true), "the fake Maven script must be executable");
        return script;
    }

    /** The number of times the fake Maven script ran: one "call" line per run. */
    private long countScriptCalls() throws IOException {
        return Files.exists(callFile) ? Files.readAllLines(callFile).size() : 0;
    }

    private boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

}
