package io.github.ralfbattenfeld.test.bootable.library.mockwebserver;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import jakarta.enterprise.context.ApplicationScoped;

import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import mockwebserver3.QueueDispatcher;
import mockwebserver3.RecordedRequest;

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
 * MockWebServer {@link ITestBootableExtension}: {@code start()} launches an OkHttp {@link MockWebServer} - an
 * in-process HTTP stub server on a real port, with no external process and nothing to install - and {@code stop()}
 * shuts it down again. A test of a bootable JAR deployment therefore gets an HTTP endpoint whose lifetime is exactly
 * the lifetime of the server it tests: the extension is started when the deployment is validated and stopped when it
 * shuts down, so the stub answers for the tests and the port is closed by the shutdown, without any test-side
 * start/stop code.
 * <p>
 * A mock is normally constructed and closed by the test itself. The difference here is the lifetime, and what it buys:
 * a deployment can be configured with the URL of this server before its first request - a deployment that calls a third
 * party over HTTP gets that URL as its base URL - and the responses can be queued before the deployment runs. The
 * requests the deployment made are recorded, so a test reads them back after the fact instead of guessing from a log.
 * <p>
 * <b>Unstubbed requests are answered, not waited for.</b> {@link MockWebServer} serves the queued response of a request
 * and blocks while its queue is empty, which for a server that lives as long as a deployment would leave the caller of
 * an unstubbed request hanging until the deployment shuts down. This extension therefore installs a dispatcher that
 * fails fast: a request without a queued response is answered with the {@value #UNSTUBBED_STATUS} the server itself
 * installs for that case. Queue a response with {@link #enqueue(MockResponse)} for the requests a test cares about.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker is the report of the effective configuration (the start
 * marker carries the base URL the server listens on), so a test asserts on the URL the deployment was configured with.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the stub
 * with {@code @BootableExtension(jvmArgs = "-Dtest.bootable.mockwebserver.port=8089")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port to listen on, {@value #DEFAULT_PORT} (the default) lets the operating system
 * pick a free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to; the path is resolved against the working
 * directory of the server JVM, the module base directory of the tests.</li>
 * </ul>
 * <p>
 * A test needs the URL of the stub, not the server object: {@link #baseUrl()} is the {@code http://host:port} a
 * deployment calls, {@link #url(String)} is one path below it. Both are derived from the port the operating system
 * picked, so nothing here assumes a port.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down. Keep {@code LoggingTestBootableExtension} of
 * that module next to it to watch the CDI lifecycle itself.
 */
@ApplicationScoped
public class MockWebServerTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the base URL in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-MOCKWEBSERVER-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-MOCKWEBSERVER-STOPPED";

    /**
     * Address the stub reports in its URL. The loopback name, not a wildcard: a stub of a test answers the tests of its
     * own host and nothing on the network.
     */
    public static final String LISTEN_ADDRESS = "localhost";

    /** Port to listen on; see {@link #start(Properties)}. */
    public static final String PORT_PROPERTY = "mockwebserver.port";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module: one
     * {@code jvmArgs} string configures both extensions, and the file then shows the whole start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Letting the operating system pick the port is the default: a fixed port collides as soon as two builds run. */
    public static final int DEFAULT_PORT = 0;

    /**
     * Status of a request the dispatcher had no queued response for. {@link QueueDispatcher#setFailFast(boolean)}
     * answers with the same status, so the report of the stub matches what the server would do for a request of its own
     * when the queue runs empty.
     */
    public static final int UNSTUBBED_STATUS = 404;

    /** What the URL accessors report before {@link #start(Properties)} and after {@code stop()}. */
    public static final String NOT_STARTED = "http://not-started";

    private static final Logger _LOGGER = Logger.getLogger(MockWebServerTestBootableExtension.class.getName());

    /** The running stub, {@code null} between {@code stop()} and the next {@code start()}. */
    private volatile MockWebServer _server;

    private volatile boolean _started;

    private volatile int _listenPort;

    /**
     * The base URL of the running stub, as a string: {@code MockWebServer} builds it from the socket it bound, and
     * every consumer of it - a marker line, an assertion, the base URL a deployment configures - wants a String. It is
     * kept, not derived on demand: after {@code stop()} the server behind it is gone, and the marker of the shutdown
     * still has to name the URL that ran.
     */
    private volatile String _baseUrl = NOT_STARTED;

    /**
     * The {@code Properties} of the {@link #start(Properties)} call that started the running stub: {@code stop()} reads
     * {@link #MARKER_FILE_PROPERTY} from them, because the configuration of the shutdown is the configuration this stub
     * was started with - the JVM system properties of a bootable JAR are not what configured it.
     */
    private volatile Properties _configuration = new Properties();

    /** How often {@link #start(Properties)} was called, however it went. */
    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    /**
     * Starts the stub: a stub that is already listening is reported and left alone, so calling {@code start()} twice
     * does not put a second listener on the port and does not drop the responses that are queued and the requests that
     * are recorded.
     *
     * @throws IllegalStateException
     *             when the stub cannot listen, e.g. because a fixed port is taken; the CDI extension records the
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
        MockWebServer server = null;
        try {
            server = new MockWebServer();
            // A request without a queued response would block on the empty queue until the deployment
            // shuts down, so the dispatcher answers it with UNSTUBBED_STATUS instead. It is installed
            // before the listen, not after: it is what the running server dispatches with.
            final var dispatcher = new QueueDispatcher();
            dispatcher.setFailFast(true);
            server.setDispatcher(dispatcher);
            server.start(port);
            // The port comes from the server, not from the configuration: with DEFAULT_PORT it is the
            // free port the operating system picked, so a test reads its base URL here instead of
            // assuming a port.
            _listenPort = server.getPort();
            _baseUrl = "http://" + LISTEN_ADDRESS + ':' + _listenPort;
            _server = server;
            _started = true;
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " port="
                    + _listenPort + " url=" + _baseUrl);
        } catch (IOException | RuntimeException ex) {
            if (server != null) {
                server.close();
            }
            _server = null;
            _started = false;
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot listen on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start MockWebServer on port " + port, ex);
        }
    }

    /**
     * Stops the stub: closes the listen socket and releases the server's threads. Repeated calls, and a call that never
     * started a stub, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var server = _server;
        final var properties = _configuration;
        _server = null;
        _started = false;
        if (server == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no MockWebServer was listening");
            return;
        }
        final var baseUrl = _baseUrl;
        try {
            server.close();
        } catch (RuntimeException ex) {
            // The port is what matters, and it is closed by close() in every case that leaves the stub half open; a
            // failure of the shutdown is reported and the marker of the shutdown is still written.
            _LOGGER.log(Level.WARNING, STOP_MARKER + " " + getClass().getName() + " shutdown failed", ex);
        }
        write(properties, STOP_MARKER + " " + getClass().getName() + " url=" + baseUrl);
    }

    /**
     * The running stub, for what the URL accessors cannot do: the recorded requests beyond {@link #takeRequest()}, the
     * responses the library can queue that this class has no helper for - a throttled body, a WebSocket upgrade, a
     * delayed response. A test that only needs the URL of the stub never has to call this.
     */
    public MockWebServer mockWebServer() {
        return requireServer();
    }

    /** {@code true} between {@code start()} and {@code stop()}. */
    public boolean isStarted() {
        return _started;
    }

    /** How often {@link #start(Properties)} was called, including repeated and failed calls. */
    public int getStartCount() {
        return _startCount.get();
    }

    /**
     * The port the stub listens on - with {@link #DEFAULT_PORT} configured, the free port the operating system picked,
     * which is why a test reads its base URL here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /**
     * The base URL of the running stub, {@code http://localhost:port}: the URL a deployment puts behind the HTTP calls
     * it makes, and the URL a test asserts against. It stays readable after {@code stop()}: the marker of the shutdown
     * has to name the URL that ran.
     */
    public String baseUrl() {
        return _baseUrl;
    }

    /** {@code baseUrl()} plus {@code path}, with or without the leading slash. */
    public String url(final String path) {
        final var baseUrl = baseUrl();
        return path.startsWith("/") ? baseUrl + path : baseUrl + '/' + path;
    }

    /**
     * Queues the response the next request is answered with. Responses are served in the order they are queued; a
     * request that arrives while the queue is empty is answered with {@value #UNSTUBBED_STATUS}.
     */
    public void enqueue(final MockResponse response) {
        requireServer().enqueue(response);
    }

    /**
     * The next request the stub recorded, waiting for one when none has arrived yet - which is what a test that reads
     * the requests of a deployment does, because the request of the deployment is still on its way.
     *
     * @throws IllegalStateException
     *             when the wait is interrupted, with the interrupt flag restored
     */
    public RecordedRequest takeRequest() {
        try {
            return requireServer().takeRequest();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for a recorded request", ex);
        }
    }

    /** How many requests the stub served since it started; a request the stub refused counts as served. */
    public int getRequestCount() {
        return requireServer().getRequestCount();
    }

    private MockWebServer requireServer() {
        final var server = _server;
        if (server == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no MockWebServer running; start() it before using it");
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
