package io.github.ralfbattenfeld.test.bootable.extension.cdi;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import jakarta.enterprise.context.ApplicationScoped;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Reference {@link ITestBootableExtension} of this deployment: it is the bean the integration tests observe.
 * {@link TestBootableCdiExtension} discovers it, calls {@code start()} on it when the CDI container of the bootable JAR
 * is up, and {@code stop()} when the container shuts down.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the server log and - when the configuration names a marker
 * file - appends that line to the file. The file is what proves the {@code stop()} of a shutdown: a bootable JAR
 * removes its install directory, {@code server.log} included, when its JVM exits, so a test cannot read the log of a
 * server it has stopped.
 * <p>
 * Configuration keys (see {@link TestBootableCdiExtension#configuration()}, i.e. system properties of the server JVM,
 * with the {@code test.bootable.} prefix stripped as well):
 * <ul>
 * <li>{@value #PROBE_PROPERTY} - an arbitrary value the test passes in; the extension reports it, which proves that
 * {@code start()} received the configuration of the running server,</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - file the start/stop markers are appended to.</li>
 * </ul>
 * Replace this bean with the extensions of your own deployment: any bean implementing the interface - with any
 * qualifier and in any scope that is active during {@code Startup} - is injected and started.
 */
@ApplicationScoped
public class LoggingTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; the integration tests assert on it. */
    public static final String START_MARKER = "TEST-BOOTABLE-EXTENSION-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-EXTENSION-STOPPED";

    /** Written with the value of {@link #PROBE_PROPERTY} as received in the {@code start()} argument. */
    public static final String PROPERTIES_MARKER = "TEST-BOOTABLE-EXTENSION-PROPERTIES";

    /**
     * Property the integration tests pass to the server JVM as {@code -Dtest.bootable.it.marker=<value>} through
     * {@code @BootableExtension(jvmArgs = ...)}; the extension reports the value it received for it.
     */
    public static final String PROBE_PROPERTY = "test.bootable.it.marker";

    /**
     * Property naming the file the markers are appended to, as {@code -Dtest.bootable.marker.file=<path>}; the path is
     * resolved against the working directory of the server JVM, the module base directory of the tests.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    private static final Logger _LOGGER = Logger.getLogger(LoggingTestBootableExtension.class.getName());

    private final AtomicBoolean _started = new AtomicBoolean();

    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write of this deployment recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    @Override
    public void start(final Properties properties) {
        _started.set(true);
        final var startCount = _startCount.incrementAndGet();
        write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount);
        write(properties, PROPERTIES_MARKER + " " + PROBE_PROPERTY + "=" + properties.getProperty(PROBE_PROPERTY));
    }

    @Override
    public void stop() {
        _started.set(false);
        write(System.getProperties(), STOP_MARKER + " " + getClass().getName());
    }

    /** Logs the marker and appends it to the marker file, if the configuration names one. */
    private void write(final Properties properties, final String marker) {
        _LOGGER.info(marker);
        final var file = properties.getProperty(MARKER_FILE_PROPERTY);
        if (file == null || file.isBlank()) {
            _LOGGER.info(marker + ": no " + MARKER_FILE_PROPERTY + " in the configuration, no marker file written");
            return;
        }
        final var path = Path.of(file).toAbsolutePath();
        _LOGGER.finest(() -> marker + ": appending to " + path + " (server CWD " + Path.of("").toAbsolutePath() + ")");
        try {
            final var parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            // The FIRST write of this deployment recreates the file, every later one appends: the server that owns the
            // file is the only writer of its content, so a test never has to delete it. Deleting it from the test JVM
            // cannot be synchronised with this process - the extension's beforeAll starts the server, which writes its
            // STARTED marker, before any code of the test class gets to run.
            final var firstWrite = _markerFileFresh.compareAndSet(false, true);
            Files.writeString(path, marker + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    firstWrite ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot write " + marker + " to " + path, ex);
        }
    }

    /** {@code true} between {@code start()} and {@code stop()}. */
    public boolean isStarted() {
        return _started.get();
    }

    /** How often this bean was started. */
    public int getStartCount() {
        return _startCount.get();
    }
}
