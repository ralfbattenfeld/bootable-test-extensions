package io.github.ralfbattenfeld.test.bootable.library.wiremock;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import jakarta.enterprise.context.ApplicationScoped;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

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
 * HTTP stub {@link ITestBootableExtension}: {@code start()} launches a WireMock {@link WireMockServer} - a real HTTP
 * stub server, on a real HTTP port, in the JVM, with no external process and nothing to install - and {@code stop()}
 * shuts it down again. A test of a bootable JAR deployment therefore gets an HTTP endpoint it controls whose lifetime
 * is exactly the lifetime of the server it tests: the extension is started when the deployment is validated and stopped
 * when it shuts down, so the stub answers for the tests and the port is closed by the shutdown, without any test-side
 * start/stop code.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker is the report of the effective configuration
 * ({@value #START_MARKER} carries the base URL), so a test asserts on the endpoint the server it is talking to really
 * uses.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the stub
 * with {@code @BootableExtension(jvmArgs = "-Dtest.bootable.wiremock.port=8090")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port to listen on, {@value #DEFAULT_PORT} (the default) lets the operating system
 * pick a free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to; the path is resolved against the working
 * directory of the server JVM, the module base directory of the tests.</li>
 * </ul>
 * <p>
 * The server itself starts with no stubs - a stub library without stubs is an endpoint that answers {@code 404} until
 * the test tells it what to answer - so a test (or the code under test's own fixture) stubs what the deployment calls,
 * through {@link #wireMockServer()}: {@code stubFor(...)}, {@code verify(...)}, {@code findRequested(...)}.
 * <p>
 * A test needs the endpoint of the stub, not the server object: {@link #baseUrl()} is the URL a deployment puts in the
 * HTTP client it configures, {@link #url()} the bare {@code http://host:port}. It is derived from the port the
 * operating system picked when no port is configured, so nothing here assumes a port.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down. Keep {@code LoggingTestBootableExtension} of
 * that module next to it to watch the CDI lifecycle itself.
 */
@ApplicationScoped
public class WireMockTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the base URL in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-WIREMOCK-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-WIREMOCK-STOPPED";

    /**
     * Address the stub reports in its endpoints. The loopback name, not a wildcard: the HTTP stub of a test answers the
     * tests of its own host and nothing on the network.
     */
    public static final String LISTEN_ADDRESS = "localhost";

    /** Port to listen on; see {@link #start(Properties)}. */
    public static final String PORT_PROPERTY = "wiremock.port";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module: one
     * {@code jvmArgs} string configures both extensions, and the file then shows the whole start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Letting the operating system pick the port is the default: a fixed port collides as soon as two builds run. */
    public static final int DEFAULT_PORT = 0;

    /** What the endpoint accessors report before {@link #start(Properties)} and after {@link #stop()}. */
    public static final String NOT_STARTED = "http://not-started";

    private static final Logger _LOGGER = Logger.getLogger(WireMockTestBootableExtension.class.getName());

    /** The running stub server, {@code null} between {@code stop()} and the next {@code start()}. */
    private volatile WireMockServer _server;

    private final AtomicBoolean _started = new AtomicBoolean();

    private volatile int _listenPort;

    /**
     * The base URL of the running stub, kept, not derived on demand: after {@code stop()} the server behind it is gone,
     * and the marker of the shutdown still has to name the endpoint that ran.
     */
    private volatile String _baseUrl = NOT_STARTED;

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
     * Starts the HTTP stub: a server that is already listening is reported and left alone, so calling {@code start()}
     * twice does not put a second listener on the port and does not reset the stubs or the recorded requests of the
     * server.
     *
     * @throws IllegalStateException
     *             when the server cannot listen, e.g. because a fixed port is taken; the CDI extension records the
     *             failure as a start failure of this extension
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_server != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already listening on " + baseUrl());
            return;
        }
        _configuration = properties;
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        WireMockServer server = null;
        try {
            final var configuration = WireMockConfiguration.wireMockConfig();
            if (port == DEFAULT_PORT) {
                // Let WireMock itself bind a free port: with dynamicPort() the port is reported by port() afterwards.
                configuration.dynamicPort();
            } else {
                configuration.port(port);
            }
            server = new WireMockServer(configuration);
            server.start();
            // The endpoint comes from the server itself, not from the configured port: with DEFAULT_PORT the free port
            // the operating system picked is what port() reports, so a test reads its endpoint here and never assumes
            // a port.
            _listenPort = server.port();
            _baseUrl = server.baseUrl();
            _server = server;
            _started.set(true);
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " baseUrl="
                    + baseUrl() + " port=" + _listenPort + " stubs=" + server.getStubMappings().size());
        } catch (RuntimeException ex) {
            if (server != null) {
                server.stop();
            }
            _server = null;
            _started.set(false);
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot listen on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start the WireMock stub server on port " + port, ex);
        }
    }

    /**
     * Stops the stub server: closes the HTTP listener and releases Jetty. Repeated calls, and a call that never started
     * a server, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var server = _server;
        final var properties = _configuration;
        _server = null;
        _started.set(false);
        if (server == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no stub server was listening");
            return;
        }
        final var baseUrl = baseUrl();
        server.stop();
        write(properties, STOP_MARKER + " " + getClass().getName() + " baseUrl=" + baseUrl);
    }

    /**
     * The running stub server, for everything a test stubs and verifies: {@code stubFor(...)}, {@code verify(...)},
     * {@code findRequested(...)}, {@code resetRequests()}. The server of a deployment is a real WireMock, so a test
     * that only needs the endpoint to point its HTTP client at never has to call this.
     */
    public WireMockServer wireMockServer() {
        return requireServer();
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
     * The port the stub listens on - with {@link #DEFAULT_PORT} configured, the free port the operating system picked,
     * which is why a test reads its endpoint here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /**
     * The base URL of the running stub - {@code http://localhost:port}, the URL a deployment puts in the HTTP client it
     * calls.
     */
    public String baseUrl() {
        return _baseUrl;
    }

    /** The {@code http://localhost:port} of the running stub, for a log line, a marker or an assertion. */
    public String url() {
        return "http://" + LISTEN_ADDRESS + ':' + _listenPort;
    }

    private WireMockServer requireServer() {
        final var server = _server;
        if (server == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no stub server running; start() it before using it");
        }
        return server;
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
            // the stub owns the content of the file, so a test never has to delete it. Deleting it from a test JVM
            // cannot be synchronised with the server JVM, which writes its STARTED marker as part of the deployment.
            final var firstWrite = _markerFileFresh.compareAndSet(false, true);
            Files.writeString(path, marker + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    firstWrite ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot write " + marker + " to " + path, ex);
        }
    }
}
