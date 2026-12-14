package io.github.ralfbattenfeld.test.bootable.library.oauth2;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import jakarta.enterprise.context.ApplicationScoped;

import no.nav.security.mock.oauth2.MockOAuth2Server;

import java.io.IOException;
import java.net.URI;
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
 * OAuth2 {@link ITestBootableExtension}: {@code start()} launches a nav {@link MockOAuth2Server} - a real OpenID
 * Connect provider, on a real HTTP port, in the JVM, with no external process and nothing to install - and
 * {@code stop()} shuts it down again. A test of a bootable JAR deployment therefore gets a token issuer whose lifetime
 * is exactly the lifetime of the server it tests: the extension is started when the deployment is validated and stopped
 * when it shuts down, so the OAuth2 endpoints answer for the tests and the port is closed by the shutdown, without any
 * test-side start/stop code.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker is the report of the effective configuration
 * ({@value #START_MARKER} carries the issuer URL and the issuer id), so a test asserts on the issuer the server it is
 * talking to really uses.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the
 * provider with
 * {@code @BootableExtension(jvmArgs = "-Dtest.bootable.oauth2.port=8089 -Dtest.bootable.oauth2.issuerId=acme")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port to listen on, {@value #DEFAULT_PORT} (the default) lets the operating system
 * pick a free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #ISSUER_ID_PROPERTY} - the issuer id the provider serves, {@value #DEFAULT_ISSUER_ID} by default; it is
 * the first path segment of every endpoint of the provider, so {@code acme} on port 8089 issues from
 * {@code http://localhost:8089/acme},</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to; the path is resolved against the working
 * directory of the server JVM, the module base directory of the tests.</li>
 * </ul>
 * <p>
 * A test needs the endpoints of the provider, not the provider object: {@link #issuerUrl()} is the {@code issuer} claim
 * a deployment validates, {@link #wellKnownUrl()} is the discovery document a deployment fetches, {@link #tokenUrl()}
 * is the endpoint a deployment posts to. All three are derived from the port the operating system picked, so nothing
 * here assumes a port.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down. Keep {@code LoggingTestBootableExtension} of
 * that module next to it to watch the CDI lifecycle itself.
 */
@ApplicationScoped
public class OAuth2TestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the issuer URL and the issuer id in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-OAUTH2-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-OAUTH2-STOPPED";

    /**
     * Address the provider reports in its endpoints. The loopback name, not a wildcard: the OAuth2 provider of a test
     * issues tokens to the tests of its own host and nothing on the network. It is also the name the mock publishes in
     * its own discovery document, so a deployment that fetches {@link #wellKnownUrl()} and then follows
     * {@code token_endpoint} ends up on the same host the extension reports.
     */
    public static final String LISTEN_ADDRESS = "localhost";

    /** Port to listen on; see {@link #start(Properties)}. */
    public static final String PORT_PROPERTY = "oauth2.port";

    /** Issuer id served by the provider; see {@link #start(Properties)}. */
    public static final String ISSUER_ID_PROPERTY = "oauth2.issuerId";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module: one
     * {@code jvmArgs} string configures both extensions, and the file then shows the whole start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Letting the operating system pick the port is the default: a fixed port collides as soon as two builds run. */
    public static final int DEFAULT_PORT = 0;

    /** Issuer id used when the configuration names none; the mock's own default, so its docs apply unchanged. */
    public static final String DEFAULT_ISSUER_ID = "default";

    /** Path of the OpenID Connect discovery document, below the issuer of the provider. */
    public static final String WELL_KNOWN_PATH = "/.well-known/openid-configuration";

    /** Path of the token endpoint, below the issuer of the provider. */
    public static final String TOKEN_PATH = "/token";

    /** What the endpoint accessors report before {@link #start(Properties)} and after {@link #stop()}. */
    public static final String NOT_STARTED = "http://not-started";

    private static final Logger _LOGGER = Logger.getLogger(OAuth2TestBootableExtension.class.getName());

    /** The running provider, {@code null} between {@code stop()} and the next {@code start()}. */
    private volatile MockOAuth2Server _server;

    private final AtomicBoolean _started = new AtomicBoolean();

    private volatile String _issuerId = DEFAULT_ISSUER_ID;

    private volatile int _listenPort;

    /**
     * The three endpoint URLs of the running provider, as strings: {@link MockOAuth2Server} reports them as
     * {@code okhttp3.HttpUrl} and every consumer of them - a marker line, an assertion, the {@code issuer} a deployment
     * configures - wants a String, so the conversion happens once, in {@link #start(Properties)}. They are kept, not
     * derived on demand: after {@code stop()} the provider behind them is gone, and the marker of the shutdown still
     * has to name the issuer that ran.
     */
    private volatile String _issuerUrl = NOT_STARTED;

    private volatile String _wellKnownUrl = NOT_STARTED + WELL_KNOWN_PATH;

    private volatile String _tokenUrl = NOT_STARTED + TOKEN_PATH;

    /**
     * The {@code Properties} of the {@link #start(Properties)} call that started the running provider: {@code stop()}
     * reads {@link #MARKER_FILE_PROPERTY} from them, because the configuration of the shutdown is the configuration
     * this provider was started with - the JVM system properties of a bootable JAR are not what configured it.
     */
    private volatile Properties _configuration = new Properties();

    /** How often {@link #start(Properties)} was called, however it went. */
    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    /**
     * Starts the OAuth2 provider: a provider that is already listening is reported and left alone, so calling
     * {@code start()} twice does not put a second listener on the port and does not reset the keys, the queued
     * responses or the recorded requests of the provider.
     *
     * @throws IllegalStateException
     *             when the provider cannot listen, e.g. because a fixed port is taken; the CDI extension records the
     *             failure as a start failure of this extension
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_server != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already listening on " + issuerUrl());
            return;
        }
        _configuration = properties;
        _issuerId = properties.getProperty(ISSUER_ID_PROPERTY, DEFAULT_ISSUER_ID);
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        MockOAuth2Server server = null;
        try {
            server = new MockOAuth2Server();
            server.start(port);
            // The endpoints come from the provider itself, not from the configured port: MockOAuth2Server builds them
            // from the socket it bound - with DEFAULT_PORT, the free port the operating system picked - and from the
            // issuer id, so a test reads its issuer and its token endpoint here and never assumes a port.
            _issuerUrl = server.issuerUrl(_issuerId).toString();
            _wellKnownUrl = server.wellKnownUrl(_issuerId).toString();
            _tokenUrl = server.tokenEndpointUrl(_issuerId).toString();
            _listenPort = URI.create(_issuerUrl).getPort();
            _server = server;
            _started.set(true);
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " issuer="
                    + issuerUrl() + " issuerId=" + _issuerId + " port=" + _listenPort + " wellKnown=" + wellKnownUrl());
        } catch (RuntimeException ex) {
            if (server != null) {
                server.shutdown();
            }
            _server = null;
            _started.set(false);
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot listen on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start the mock OAuth2 server on port " + port, ex);
        }
    }

    /**
     * Stops the provider: closes the HTTP listener and releases Jetty. Repeated calls, and a call that never started a
     * provider, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var server = _server;
        final var properties = _configuration;
        _server = null;
        _started.set(false);
        if (server == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no OAuth2 server was listening");
            return;
        }
        final var issuer = issuerUrl();
        server.shutdown();
        write(properties, STOP_MARKER + " " + getClass().getName() + " issuer=" + issuer);
    }

    /**
     * The running provider, for what the endpoints cannot do: queue a token response, mint a token with claims a test
     * chooses, read the requests the provider recorded. The provider of a deployment is a real OAuth2 server, so a test
     * that only needs its endpoints never has to call this.
     */
    public MockOAuth2Server oauth2Server() {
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
     * The port the provider listens on - with {@link #DEFAULT_PORT} configured, the free port the operating system
     * picked, which is why a test reads its endpoints here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /** The issuer id in effect, {@link #DEFAULT_ISSUER_ID} when the configuration named none. */
    public String getIssuerId() {
        return _issuerId;
    }

    /**
     * The issuer URL of the running provider - {@code http://localhost:port/issuerId}, the value a deployment puts in
     * the {@code iss} claim of the tokens it accepts and the value a token of this provider carries.
     */
    public String issuerUrl() {
        return _issuerUrl;
    }

    /** The OpenID Connect discovery document of the running provider. */
    public String wellKnownUrl() {
        return _wellKnownUrl;
    }

    /** The token endpoint of the running provider, the URL a test posts a token request to. */
    public String tokenUrl() {
        return _tokenUrl;
    }

    /** The {@code http://localhost:port} of the running provider, for a log line, a marker or an assertion. */
    public String url() {
        return "http://" + LISTEN_ADDRESS + ':' + _listenPort;
    }

    private MockOAuth2Server requireServer() {
        final var server = _server;
        if (server == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no OAuth2 server running; start() it before using it");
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
            // the provider owns the content of the file, so a test never has to delete it. Deleting it from a test JVM
            // cannot be synchronised with the server JVM, which writes its STARTED marker as part of the deployment.
            final var firstWrite = _markerFileFresh.compareAndSet(false, true);
            Files.writeString(path, marker + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    firstWrite ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot write " + marker + " to " + path, ex);
        }
    }
}
