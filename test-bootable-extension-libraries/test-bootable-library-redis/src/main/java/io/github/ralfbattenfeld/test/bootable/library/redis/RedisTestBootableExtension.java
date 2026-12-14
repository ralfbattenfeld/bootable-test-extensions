package io.github.ralfbattenfeld.test.bootable.library.redis;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import jakarta.enterprise.context.ApplicationScoped;

import com.github.fppt.jedismock.RedisServer;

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
 * Redis {@link ITestBootableExtension}: {@code start()} launches a real Redis server - the RESP protocol implementation
 * of jedis-mock, listening on a {@code ServerSocket} inside the JVM of the deployment - and {@code stop()} shuts it
 * down again. A test of a bootable JAR deployment therefore gets a key-value store whose lifetime is exactly the
 * lifetime of the server it tests: the extension is started when the deployment is validated and stopped when it shuts
 * down, so the store answers for the tests and the data lives in the memory of the server JVM, gone with the shutdown,
 * without any test-side start/stop code.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker is the report of the effective configuration
 * ({@value #START_MARKER} carries the connection URL), so a test asserts on the endpoint the server it is talking to
 * really uses.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the
 * server with {@code @BootableExtension(jvmArgs = "-Dtest.bootable.redis.port=6379")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port to listen on, {@value #DEFAULT_PORT} (the default) lets jedis-mock pick a free
 * one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to; the path is resolved against the working
 * directory of the server JVM, the module base directory of the tests.</li>
 * </ul>
 * <p>
 * The server starts empty - no keys until a client stores them - so a test stores what the deployment stores through a
 * Jedis client of the endpoint this extension reports, {@link #getListenPort()}:
 * {@code new Jedis(LISTEN_ADDRESS, getListenPort())}. The Jedis client comes in transitively - jedis-mock declares
 * {@code redis.clients:jedis} as a compile dependency, so the deployment that carries this library gets the client from
 * the same dependency.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down. Keep {@code LoggingTestBootableExtension} of
 * that module next to it to watch the CDI lifecycle itself.
 */
@ApplicationScoped
public class RedisTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the connection URL in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-REDIS-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-REDIS-STOPPED";

    /**
     * Address the server listens on and the host a client connects to. The loopback address, not a wildcard: the store
     * of a test answers the tests of its own host and nothing on the network.
     */
    public static final String LISTEN_ADDRESS = "localhost";

    /** Port to listen on; see {@link #start(Properties)}. */
    public static final String PORT_PROPERTY = "redis.port";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module: one
     * {@code jvmArgs} string configures both extensions, and the file then shows the whole start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Letting the server pick a free port is the default: a fixed port collides as soon as two builds run. */
    public static final int DEFAULT_PORT = 0;

    /** What the endpoint accessors report before {@link #start(Properties)} and after {@code stop()}. */
    public static final String NOT_STARTED = "redis://not-started";

    private static final Logger _LOGGER = Logger.getLogger(RedisTestBootableExtension.class.getName());

    /**
     * The running server, {@code null} between {@code stop()} and the next {@code start()}: stopping it closes the
     * {@code ServerSocket} and drops every key, so the next start is a fresh store.
     */
    private volatile RedisServer _server;

    private final AtomicBoolean _started = new AtomicBoolean();

    private volatile int _listenPort;

    /**
     * The connection URL of the running server, kept, not derived on demand: after {@code stop()} the server behind it
     * is gone, and the marker of the shutdown still has to name the endpoint that ran.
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
     * Starts the Redis server: a server that is already running is reported and left alone, so calling {@code start()}
     * twice does not put a second listener on the port and does not drop the data of the running server.
     *
     * @throws IllegalStateException
     *             when the server cannot start - a fixed port is taken or the listen socket fails to open; the CDI
     *             extension records the failure as a start failure of this extension
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_server != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already running on " + connectionString());
            return;
        }
        _configuration = properties;
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        try {
            // port 0 (the default): the server picks a free port itself; a configured port: the server binds that
            // one. Either way the bound port is read back from the server after start(), so a test never has to
            // assume which port the running store listens on.
            final RedisServer server = port == DEFAULT_PORT ? RedisServer.newRedisServer()
                    : RedisServer.newRedisServer(port);
            server.start();
            // getBindPort() throws only when the server is not running - start() above has returned by now.
            final int listenPort = server.getBindPort();
            _server = server;
            _listenPort = listenPort;
            _connectionString = "redis://" + LISTEN_ADDRESS + ':' + listenPort;
            _started.set(true);
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " connectionString=" + connectionString() + " port=" + listenPort);
        } catch (IOException | RuntimeException ex) {
            _server = null;
            _started.set(false);
            _LOGGER.log(Level.SEVERE,
                    START_MARKER + " " + getClass().getName() + " cannot start the Redis server on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start the Redis server on port " + port, ex);
        }
    }

    /**
     * Stops the Redis server: closes its listen socket and drops every key it held. Repeated calls, and a call that
     * never started a server, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var server = _server;
        final var properties = _configuration;
        _server = null;
        _started.set(false);
        if (server == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no Redis server was running");
            return;
        }
        final var connectionString = connectionString();
        try {
            // Closes the listen socket: the port of the stopped server is closed again.
            server.stop();
        } catch (IOException ex) {
            _LOGGER.log(Level.SEVERE, "cannot stop the Redis server at " + connectionString, ex);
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
     * The port the server listens on - with {@link #DEFAULT_PORT} configured, the free port the server picked, which is
     * why a test reads its endpoint here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /**
     * The connection URL of the running server - {@code redis://localhost:port} - and the running server itself, for a
     * test that inspects what the store holds.
     */
    public RedisServer redisServer() {
        return _server;
    }

    /**
     * The connection URL of the running server - {@code redis://localhost:port}, the URL a deployment reports as the
     * endpoint of its store; a client connects with {@code new Jedis(LISTEN_ADDRESS, getListenPort())}.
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
