package io.github.ralfbattenfeld.test.bootable.library.mongo;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import jakarta.enterprise.context.ApplicationScoped;

import de.flapdoodle.commons.reverse.TransitionWalker;
import de.flapdoodle.commons.reverse.transitions.Start;
import de.flapdoodle.embed.mongo.config.Net;
import de.flapdoodle.embed.mongo.distribution.Version;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;

import java.io.IOException;
import java.net.ServerSocket;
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
 * MongoDB {@link ITestBootableExtension}: {@code start()} launches a real MongoDB server - a mongod child process of
 * the version named below, downloaded into a local cache by de.flapdoodle.embed.mongo on first start - and
 * {@code stop()} shuts it down again and removes its data directory. A test of a bootable JAR deployment therefore gets
 * a real database whose lifetime is exactly the lifetime of the server it tests: the extension is started when the
 * deployment is validated and stopped when it shuts down, so the server answers for the tests and the data directory is
 * gone with the shutdown, without any test-side start/stop code.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker is the report of the effective configuration
 * ({@value #START_MARKER} carries the connection string), so a test asserts on the endpoint the server it is talking to
 * really uses.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the
 * server with {@code @BootableExtension(jvmArgs = "-Dtest.bootable.mongo.port=27017")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port to listen on, {@value #DEFAULT_PORT} (the default) lets this extension pick a
 * free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #VERSION_PROPERTY} - the mongod version to run, the constant name of {@link Version Main} (e.g.
 * {@code V8_0}); the default is {@value #DEFAULT_VERSION},</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to; the path is resolved against the working
 * directory of the server JVM, the module base directory of the tests.</li>
 * </ul>
 * <p>
 * The server starts empty - a database server without collections until a client creates them - so a test stores what
 * the deployment stores through a client of the connection string this extension reports, {@link #connectionString()}:
 * {@code MongoClients.create(connectionString())}. This module's main code never touches the MongoDB driver (it is an
 * optional dependency of de.flapdoodle.embed.mongo); a deployment that stores data declares
 * {@code org.mongodb:mongodb-driver-sync} itself, at the version the BOM of this project manages.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down. Keep {@code LoggingTestBootableExtension} of
 * that module next to it to watch the CDI lifecycle itself.
 */
@ApplicationScoped
public class MongoTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the connection string in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-MONGO-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-MONGO-STOPPED";

    /**
     * Address the server listens on and the host the connection string reports. The loopback address, not a wildcard:
     * the database of a test answers the tests of its own host and nothing on the network.
     */
    public static final String LISTEN_ADDRESS = "localhost";

    /** Port to listen on; see {@link #start(Properties)}. */
    public static final String PORT_PROPERTY = "mongo.port";

    /**
     * Mongod version to run, the constant name of {@link Version Main} (e.g. {@code V8_0}); see
     * {@link #start(Properties)}.
     */
    public static final String VERSION_PROPERTY = "mongo.version";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module: one
     * {@code jvmArgs} string configures both extensions, and the file then shows the whole start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Letting this extension pick a free port is the default: a fixed port collides as soon as two builds run. */
    public static final int DEFAULT_PORT = 0;

    /** What the endpoint accessors report before {@link #start(Properties)} and after {@link #stop()}. */
    public static final String NOT_STARTED = "mongodb://not-started";

    /**
     * The mongod version the server runs with when {@value #VERSION_PROPERTY} names none. A recent major version:
     * de.flapdoodle.embed.mongo downloads its binary into a local cache on first start, so the version only has to
     * exist as a published MongoDB distribution - nothing is pre-installed.
     */
    public static final Version.Main DEFAULT_VERSION = Version.Main.V8_0;

    private static final Logger _LOGGER = Logger.getLogger(MongoTestBootableExtension.class.getName());

    /**
     * The running server, {@code null} between {@code stop()} and the next {@code start()}: closing it stops mongod and
     * removes the data directory the server runs in.
     */
    private volatile TransitionWalker.ReachedState<RunningMongodProcess> _running;

    private final AtomicBoolean _started = new AtomicBoolean();

    private volatile int _listenPort;

    /**
     * The connection string of the running server, kept, not derived on demand: after {@code stop()} the server behind
     * it is gone, and the marker of the shutdown still has to name the endpoint that ran.
     */
    private volatile String _connectionString = NOT_STARTED;

    /**
     * The {@code Properties} of the {@link #start(Properties)} call that started the running server: {@code stop()}
     * reads {@link #MARKER_FILE_PROPERTY} from them, because the configuration of the shutdown is the configuration
     * this server was started with - the JVM system properties of a bootable JAR are not what configured it.
     */
    private volatile Properties _configuration = new Properties();

    /** How often {@link #start(Properties)} was called, however it went. */
    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    /**
     * Starts the MongoDB server: a server that is already running is reported and left alone, so calling
     * {@code start()} twice does not put a second mongod on the port and does not drop the data of the running server.
     *
     * @throws IllegalStateException
     *             when the server cannot start - a fixed port is taken, the configured version is no constant of
     *             {@link Version Main}, or the mongod process fails to start (its binary could not be downloaded or the
     *             machine cannot run it); the CDI extension records the failure as a start failure of this extension
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_running != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already running on " + connectionString());
            return;
        }
        _configuration = properties;
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        final var version = versionProperty(properties);
        final var listenPort = port == DEFAULT_PORT ? freePort() : port;
        try {
            final Mongod mongod = Mongod.builder().from(Mongod.instance())
                    .net(Start.to(Net.class).initializedWith(Net.of("127.0.0.1", listenPort, false))).build();
            // start() runs mongod as a child process and returns when the server accepts connections; the returned
            // state is the handle of the shutdown - closing it stops mongod and removes the data directory.
            final var running = mongod.start(version);
            _listenPort = listenPort;
            _connectionString = "mongodb://" + LISTEN_ADDRESS + ':' + listenPort;
            _running = running;
            _started.set(true);
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " connectionString=" + connectionString() + " port=" + _listenPort + " version=" + version);
        } catch (RuntimeException ex) {
            _running = null;
            _started.set(false);
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot start mongod on port "
                    + listenPort + " version " + version, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + listenPort + ' ' + ex);
            throw new IllegalStateException("cannot start the MongoDB server on port " + listenPort + ' ' + version,
                    ex);
        }
    }

    /**
     * Stops the MongoDB server: stops the mongod child process and removes its data directory. Repeated calls, and a
     * call that never started a server, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var running = _running;
        final var properties = _configuration;
        _running = null;
        _started.set(false);
        if (running == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no MongoDB server was running");
            return;
        }
        final var connectionString = connectionString();
        try {
            // Closes the reached state: stops mongod with its shutdown command and removes the data directory.
            running.close();
        } catch (RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot stop the MongoDB server at " + connectionString, ex);
        }
        write(properties, STOP_MARKER + " " + getClass().getName() + " connectionString=" + connectionString);
    }

    /** {@code true} between {@code start()} and {@code stop()}. */
    public boolean isStarted() {
        return _started.get();
    }

    /** How often {@link #start(Properties)} was called, including repeated and failed calls. */
    public int getStartCount() {
        return _startCount.get();
    }

    /**
     * The port the server listens on - with {@link #DEFAULT_PORT} configured, the free port this extension picked,
     * which is why a test reads its endpoint here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /**
     * The connection string of the running server - {@code mongodb://localhost:port}, the URL a deployment puts in the
     * {@code MongoClient} it creates.
     */
    public String connectionString() {
        return _connectionString;
    }

    private static int intProperty(final Properties properties, final String name, final int defaultValue) {
        final var value = properties.getProperty(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + '=' + value + " is not a port number", ex);
        }
    }

    private static Version.Main versionProperty(final Properties properties) {
        final var value = properties.getProperty(VERSION_PROPERTY);
        if (value == null || value.isBlank()) {
            return DEFAULT_VERSION;
        }
        return Version.Main.valueOf(value.trim());
    }

    /**
     * A free port of this host: bind port 0, read the port the operating system assigned, release it again. The mongod
     * binary of flapdoodle does not report which port it bound when it was asked for 0, so the port has to be known
     * before mongod starts; the window between the release and the bind is the usual one of this pattern.
     */
    private static int freePort() {
        try (final var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException("cannot pick a free port for the MongoDB server", ex);
        }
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
        try {
            final var parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            // The FIRST write of this extension recreates the file, every later one appends: the process that started
            // the server owns the content of the file, so a test never has to delete it. Deleting it from a test JVM
            // cannot be synchronised with the server JVM, which writes its STARTED marker as part of the deployment.
            final var firstWrite = _markerFileFresh.compareAndSet(false, true);
            Files.writeString(path, marker + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    firstWrite ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot write " + marker + " to " + path, ex);
        }
    }
}
