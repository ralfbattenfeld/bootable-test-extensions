package io.github.ralfbattenfeld.test.bootable.extension.cdi;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.BootableJarConfig;
import io.github.ralfbattenfeld.test.bootable.extension.BootableRunner;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static io.github.ralfbattenfeld.test.bootable.extension.cdi.BootableJarStartIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.cdi.BootableJarStartIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.cdi.BootableJarStartIT.MANAGEMENT_PORT;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Asserts what {@link TestBootableCdiExtension} does inside the bootable JAR: as a CDI portable extension it discovers
 * every bean of the deployment that implements {@code ITestBootableExtension} in its {@code AfterDeploymentValidation}
 * observer, calls {@code start(Properties)} on all of them once the CDI container is up, and {@code stop()} on them
 * when the container shuts down. The extension runs in the server JVM, so the test reaches it through the two channels
 * a deployment has: the {@value #LOG_FILE} the server writes (which proves what happened while it runs) and the marker
 * file {@link LoggingTestBootableExtension} appends to, named by the
 * {@value LoggingTestBootableExtension#MARKER_FILE_PROPERTY} system property the test passes as {@code jvmArgs}. The
 * marker file is the only channel that survives a shutdown: the bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits, which is why the {@code stop()} of the shutdown can only be observed
 * in that file. The server that is started for this class recreates that file on its first marker, so it is the only
 * writer of its content and the class must not delete it: the extension's {@code beforeAll} starts the server, and that
 * server writes its {@code start()} marker, before any code of this class gets to run. The probe property the class
 * passes as {@code jvmArgs} travels the same way and is logged back by the extension, which proves that {@code start()}
 * received the configuration of the running server. The class must not share the server of the class that runs before
 * it (failsafe {@code runOrder=alphabetical}), because then its {@code jvmArgs} would never reach a server:
 * {@link BootableJarStartIT} stops the server it started, so this class starts its own. Named *IT so failsafe runs it
 * in the integration-test phase, after the wildfly-maven-plugin has produced the bootable JAR in the package phase.
 */
@BootableExtensions(@BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, jvmArgs = "-D"
        + LoggingTestBootableExtension.PROBE_PROPERTY + "=" + CdiExtensionStartedIT.PROBE_VALUE + " -D"
        + LoggingTestBootableExtension.MARKER_FILE_PROPERTY + "="
        + CdiExtensionStartedIT.MARKER_FILE, startupTimeout = 90, shutdownTimeout = 5))
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("TestBootableCdiExtension starts every ITestBootableExtension bean of the deployment")
class CdiExtensionStartedIT {

    /** Value the test asks the server JVM to carry in {@link LoggingTestBootableExtension#PROBE_PROPERTY}. */
    static final String PROBE_VALUE = "cdi-it";

    /** Marker file of this class, relative to the server's working directory, the module base directory. */
    static final String MARKER_FILE = "target/cdi-extension-markers-it.txt";

    private static final Path MARKER_FILE_PATH = Path.of(MARKER_FILE);

    private static final String LOG_FILE = BootableJarStartIT.INSTALL_DIR + "/standalone/log/server.log";

    private static final String EXTENSION_BEAN = LoggingTestBootableExtension.class.getName();

    @Test
    @Order(1)
    @DisplayName("the CDI extension discovers the extension beans of the deployment")
    void extensionBeansAreDiscovered() throws Exception {
        final var log = serverLog();
        assertTrue(
                log.contains(TestBootableCdiExtension.LOG_MARKER + " found 1 ITestBootableExtension bean(s): ["
                        + EXTENSION_BEAN + "]"),
                () -> EXTENSION_BEAN + " is not the single discovered extension bean: " + lineOf(log, " found "));
    }

    @Test
    @Order(2)
    @DisplayName("start() is called on every extension bean, without failures")
    void everyExtensionIsStarted() throws Exception {
        final var log = serverLog();
        assertTrue(log.contains(TestBootableCdiExtension.LOG_MARKER + " start() of " + EXTENSION_BEAN),
                () -> "start() was not called on " + EXTENSION_BEAN + ": " + lineOf(log, " start() of"));
        // "... started N of N extension(s), failures: []" - N is the number of extension beans of the
        // module, the empty list is the assertion: no extension bean may report a start failure.
        assertTrue(log.contains("extension(s), failures: []"),
                () -> "an extension bean reported a start failure: " + lineOf(log, "extension(s), failures:"));
        awaitMarkerFile(10_000, LoggingTestBootableExtension.START_MARKER + " " + EXTENSION_BEAN);
    }

    @Test
    @Order(3)
    @DisplayName("start() receives the Properties built from the server JVM configuration")
    void startReceivesTheServerProperties() throws Exception {
        final var expected = LoggingTestBootableExtension.PROPERTIES_MARKER + " "
                + LoggingTestBootableExtension.PROBE_PROPERTY + "=" + PROBE_VALUE;
        final var log = serverLog();
        assertTrue(log.contains(expected),
                () -> "the extension did not see -D" + LoggingTestBootableExtension.PROBE_PROPERTY + "=" + PROBE_VALUE
                        + " in its start() Properties: " + lineOf(log, LoggingTestBootableExtension.PROPERTIES_MARKER));
        awaitMarkerFile(10_000, expected);
    }

    @Test
    @Order(99)
    @DisplayName("stop() is called on the extensions when the server shuts down")
    void extensionsAreStoppedOnShutdown() throws Exception {
        new BootableRunner().shutdown(shutdownConfig());
        // The :shutdown stops the CDI container, which fires the Shutdown event the extension observes
        // and whose observer calls stop(). The server JVM deletes its install dir on exit, so this is
        // asserted on the marker file, not on the server log.
        awaitMarkerFile(30_000, LoggingTestBootableExtension.START_MARKER + " " + EXTENSION_BEAN,
                LoggingTestBootableExtension.STOP_MARKER + " " + EXTENSION_BEAN);
    }

    @AfterAll
    static void ensureServerIsShutDown() throws Exception {
        // Idempotent: BootableRunner.shutdown() checks ServerManager.isRunning() first.
        new BootableRunner().shutdown(shutdownConfig());
    }

    private static BootableJarConfig shutdownConfig() {
        return BootableJarConfig.builder().bootableJar(BootableJarStartIT.BOOTABLE_JAR)
                .installDir(BootableJarStartIT.INSTALL_DIR).managementPort(BootableJarStartIT.MANAGEMENT_PORT)
                .startupTimeout(30).shutdownTimeout(5).build();
    }

    private static String serverLog() throws Exception {
        final var log = BootableJarStartIT.SERVER_LOG;
        assertTrue(Files.isRegularFile(log), "server log not found at " + log);
        return Files.readString(log);
    }

    /**
     * Waits until the marker file contains every marker. The wait is not a convenience: the markers are written by the
     * server process, and {@code start()} logs its marker <em>before</em> it appends it to the file, so a test that
     * read the file straight away can lose that write by microseconds.
     */
    private static void awaitMarkerFile(final long timeoutMillis, final String... markers) throws Exception {
        final var deadline = System.currentTimeMillis() + timeoutMillis;
        do {
            if (Files.isRegularFile(MARKER_FILE_PATH)
                    && Arrays.stream(markers).allMatch(Files.readString(MARKER_FILE_PATH)::contains)) {
                return;
            }
            Thread.sleep(200);
        } while (System.currentTimeMillis() < deadline);
        fail("not every of " + Arrays.toString(markers) + " in " + MARKER_FILE_PATH + " within " + timeoutMillis
                + "ms");
    }

    /** The last log line containing {@code needle}, for a readable assertion message. */
    private static String lineOf(final String log, final String needle) {
        var line = "<none>";
        for (var candidate : log.split("\n")) {
            if (candidate.contains(needle)) {
                line = candidate.strip();
            }
        }
        return line;
    }
}
