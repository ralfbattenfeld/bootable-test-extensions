package io.github.ralfbattenfeld.test.bootable.library.kafkatoxiproxy;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;
import io.github.ralfbattenfeld.test.bootable.library.kafka.KafkaTestBootableExtension;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Kafka chaos {@link ITestBootableExtension}: {@code start()} puts a
 * <a href="https://github.com/Shopify/toxiproxy">ToxiProxy</a> in front of the Kafka broker of the deployment and
 * {@code stop()} takes that proxy away again, so a test can cut, slow down, throttle or otherwise poison the traffic of
 * its producers and consumers on purpose - the chaos testing of the Kafka library of this project. The proxy is driven
 * through the pure Java client {@code eu.rekawek.toxiproxy:toxiproxy-java} ( {@value #TOXIPROXY_VERSION_NOTE}), which
 * talks the HTTP API of a ToxiProxy server; the server itself is the Go binary of the ToxiProxy project, and this
 * extension either finds it running where {@value #HOST_PROPERTY}:{@value #PORT_PROPERTY} says or starts it from the
 * binary {@value #EXECUTABLE_PROPERTY} names (and stops it again in {@code stop()}).
 * <p>
 * The upstream of the proxy is the endpoint of the broker of the deployment: this extension injects the
 * {@link KafkaTestBootableExtension} bean of the same deployment - the CDI extension starts it first, its bean
 * identifier sorts before this one - and takes the listen address and port it reports. {@value #UPSTREAM_PROPERTY}
 * names an explicit {@code host:port} instead, for a broker this extension does not start and for the tests of this
 * module that run without one.
 * <p>
 * The data plane only flows through the proxy when the broker advertises the proxy's endpoint: a Kafka client takes the
 * bootstrap endpoint from {@code bootstrap.servers}, but every further connection - the records of a producer, the
 * partitions of a consumer - goes to the endpoint the broker's metadata names, the {@code advertised.listeners} entry
 * of its listener. So a test that wants its produce and consume transactions to see the toxics configures the broker of
 * the deployment to advertise the proxy, with a fixed {@value #LISTEN_PORT_PROPERTY} for the proxy:
 *
 * <pre>
 * -Dtest.bootable.kafka.port=19092
 * -Dtest.bootable.kafka.brokerConfig=advertised.listeners=PLAINTEXT://127.0.0.1:19093
 * -Dtest.bootable.toxiproxy.listenPort=19093
 * </pre>
 *
 * and then points its clients at {@link #bootstrapServers()} - the {@code 127.0.0.1:19093} above - instead of at the
 * broker. Without that pairing the proxy still chaoses the bootstrap connection itself (the metadata fetch), which is
 * what a test of a client's reconnect and retry behaviour needs.
 * <p>
 * A deployment with that pairing starts no fixture topics on the Kafka extension: that extension starts before this one
 * - its bean identifier sorts first - and the admin client its fixture topics are created with would follow the
 * advertised endpoint, the listen endpoint of this proxy, on which nothing listens yet. The topics of such a deployment
 * are created through the proxy instead, a transaction over the chaotic path like every other one.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, the same {@value #MARKER_FILE_PROPERTY} key and the same file as the other libraries
 * of this project, so one marker file shows the whole sequence of a deployment: the Kafka broker started, the proxy
 * started in front of it, and both stopped again.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped:
 * <ul>
 * <li>{@value #HOST_PROPERTY} - host of the ToxiProxy server API, {@value #DEFAULT_HOST} by default,</li>
 * <li>{@value #PORT_PROPERTY} - port of the ToxiProxy server API, {@value #DEFAULT_PORT} by default,</li>
 * <li>{@value #EXECUTABLE_PROPERTY} - optional path of a {@code toxiproxy-server} binary; when set and no server
 * answers on the API address, {@code start()} starts one ({@code -host <host> -port <port>}) and {@code stop()} stops
 * it again,</li>
 * <li>{@value #PROXY_NAME_PROPERTY} - name of the proxy in front of the broker, {@value #DEFAULT_PROXY_NAME} by
 * default; a proxy of that name that already exists on the server is reused, not replaced,</li>
 * <li>{@value #UPSTREAM_PROPERTY} - explicit {@code host:port} upstream of the proxy; without it the endpoint of the
 * injected {@link KafkaTestBootableExtension} bean is the upstream,</li>
 * <li>{@value #LISTEN_HOST_PROPERTY} - host the proxy listens on, {@value #DEFAULT_LISTEN_HOST} by default,</li>
 * <li>{@value #LISTEN_PORT_PROPERTY} - port the proxy listens on, {@value #DEFAULT_LISTEN_PORT} (the default) lets the
 * ToxiProxy server pick a free one; read it back with {@link #bootstrapServers()}. See the note on the data plane
 * above: data-plane chaos needs a fixed port,</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to.</li>
 * </ul>
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down.
 */
@ApplicationScoped
public class KafkaToxiproxyTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the API, the proxy and the endpoints in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-KAFKA-TOXIPROXY-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-KAFKA-TOXIPROXY-STOPPED";

    /** Host of the ToxiProxy server API; see {@link #start(Properties)}. */
    public static final String HOST_PROPERTY = "toxiproxy.host";

    /** Port of the ToxiProxy server API; see {@link #start(Properties)}. */
    public static final String PORT_PROPERTY = "toxiproxy.port";

    /**
     * Path of a {@code toxiproxy-server} binary: when set and no server answers on the API address, {@code start()}
     * starts one from it and {@code stop()} stops it again. See {@link #start(Properties)}.
     */
    public static final String EXECUTABLE_PROPERTY = "toxiproxy.executable";

    /** Name of the proxy in front of the broker; a proxy of that name that already exists is reused. */
    public static final String PROXY_NAME_PROPERTY = "toxiproxy.proxyName";

    /** Explicit {@code host:port} upstream of the proxy; see {@link #start(Properties)}. */
    public static final String UPSTREAM_PROPERTY = "toxiproxy.upstream";

    /** Host the proxy listens on; see the data-plane note in the class javadoc. */
    public static final String LISTEN_HOST_PROPERTY = "toxiproxy.listenHost";

    /** Port the proxy listens on, {@value #DEFAULT_LISTEN_PORT} letting the server pick one. */
    public static final String LISTEN_PORT_PROPERTY = "toxiproxy.listenPort";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module and in
     * the other library modules: one {@code jvmArgs} string configures them all, and the file then shows the whole
     * start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Loopback, not a wildcard: the proxy of a test serves the tests of its own host. */
    public static final String DEFAULT_HOST = "127.0.0.1";

    /** The port the ToxiProxy server listens on when nothing says otherwise. */
    public static final int DEFAULT_PORT = 8474;

    /** Name of the proxy in front of the broker when the configuration names none. */
    public static final String DEFAULT_PROXY_NAME = "kafka";

    /** Same host for the listen endpoint: the proxy serves the tests of its own host. */
    public static final String DEFAULT_LISTEN_HOST = "127.0.0.1";

    /** Letting the ToxiProxy server pick the listen port is the default; see the data-plane note above. */
    public static final int DEFAULT_LISTEN_PORT = 0;

    /** Note on the toxiproxy-java version the behaviour documented in the class javadoc was verified against. */
    static final String TOXIPROXY_VERSION_NOTE = "2.1.11";

    /** How long {@link #start(Properties)} waits for a server it started itself to answer on the API address. */
    static final int SERVER_READY_TIMEOUT_MS = 15_000;

    /** Poll interval of that wait. */
    static final int SERVER_READY_POLL_MS = 100;

    private static final Logger _LOGGER = Logger.getLogger(KafkaToxiproxyTestBootableExtension.class.getName());

    /**
     * The Kafka extension of the same deployment, the bean whose broker sits behind the proxy. Injected by the
     * container in a deployment; {@code null} in the unit test of this module, which constructs this extension directly
     * and configures {@value #UPSTREAM_PROPERTY} instead.
     */
    @Inject
    private KafkaTestBootableExtension _kafka;

    /** The client of the ToxiProxy server API, {@code null} between {@code stop()} and the next {@code start()}. */
    private volatile ToxiproxyClient _client;

    /** The proxy in front of the broker, {@code null} between {@code stop()} and the next {@code start()}. */
    private volatile Proxy _proxy;

    /**
     * {@code true} when {@link #start(Properties)} created the proxy: only a proxy this extension created is deleted
     * again in {@code stop()}, a proxy that already existed on the server belongs to whoever created it.
     */
    private final AtomicBoolean _createdProxy = new AtomicBoolean();

    /** The ToxiProxy server process {@link #start(Properties)} started, {@code null} for an external server. */
    private volatile Process _serverProcess;

    private final AtomicBoolean _started = new AtomicBoolean();

    /** The {@code host:port} clients are told to use: the listen endpoint of the proxy. */
    private volatile String _bootstrapServers = "not-started";

    /** The {@code host:port} the proxy forwards to: the endpoint of the broker. */
    private volatile String _upstream = "not-started";

    /** The {@code http://host:port} of the ToxiProxy server API. */
    private volatile String _apiUrl = "not-started";

    /**
     * The {@code Properties} of the {@link #start(Properties)} call that started the running proxy: {@code stop()}
     * reads {@link #MARKER_FILE_PROPERTY} from them, because the configuration of the shutdown is the configuration
     * this proxy was started with - the JVM system properties of a bootable JAR are not what configured it.
     */
    private volatile Properties _configuration = new Properties();

    /** How often {@link #start(Properties)} was called, however it went. */
    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    /**
     * Starts the chaos proxy: a proxy that is already running is reported and left alone, so calling {@code start()}
     * twice does not put a second proxy on the port and does not reset the toxics of the running one.
     * <p>
     * When this method returns, the ToxiProxy server answers on its API address - started from
     * {@value #EXECUTABLE_PROPERTY} when no server was running there - and the proxy of {@value #PROXY_NAME_PROPERTY}
     * forwards {@value #LISTEN_HOST_PROPERTY}:{@value #LISTEN_PORT_PROPERTY} to the endpoint of the broker, so
     * {@link #bootstrapServers()} reports the endpoint a chaotic client of the deployment uses and {@link #client()}
     * and {@link #proxy()} drive the toxics. Any failure of that is undone - the proxy deleted again when this call
     * created it, the server stopped again when this call started it - reported in the marker file and thrown, so no
     * deployment ever sees a proxy that is half up.
     *
     * @throws IllegalStateException
     *             when no ToxiProxy server answers and none could be started, the upstream of the proxy cannot be
     *             resolved or the proxy cannot be created on the server
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_started.get() && _proxy != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already running, " + bootstrapServers() + " -> " + _upstream);
            return;
        }
        _configuration = properties;
        final var host = properties.getProperty(HOST_PROPERTY, DEFAULT_HOST).trim();
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        final var executable = properties.getProperty(EXECUTABLE_PROPERTY, "").trim();
        final var proxyName = properties.getProperty(PROXY_NAME_PROPERTY, DEFAULT_PROXY_NAME).trim();
        final var listen = properties.getProperty(LISTEN_HOST_PROPERTY, DEFAULT_LISTEN_HOST).trim() + ':'
                + intProperty(properties, LISTEN_PORT_PROPERTY, DEFAULT_LISTEN_PORT);
        ToxiproxyClient client = null;
        Process server = null;
        Proxy proxy = null;
        var created = false;
        try {
            // The configuration before the server: a broken upstream must fail the start without putting a server
            // process on the machine first.
            final var upstream = resolveUpstream(properties);
            // Then the server: every call below is an HTTP call to its API, and a test that did not start one needs
            // to know that before the proxy is anywhere.
            final var connected = connect(host, port, executable);
            client = connected.client();
            server = connected.server();
            // A proxy of the name that already exists on the server belongs to whoever created it: reuse it and its
            // toxics, and leave it on the server in stop(). The 404 of a proxy the server does not carry carries the
            // "error" key the client expects, so the client turns it into the null of "not there".
            final var existing = client.getProxyOrNull(proxyName);
            if (existing != null) {
                proxy = existing;
            } else {
                proxy = client.createProxy(proxyName, listen, upstream);
                created = true;
            }
            // The listen endpoint the server reports back, with the port it picked for port 0 in it.
            _bootstrapServers = proxy.getListen();
            _upstream = upstream;
            _apiUrl = "http://" + host + ':' + port;
            _client = client;
            _proxy = proxy;
            _createdProxy.set(created);
            _serverProcess = server;
            _started.set(true);
            write(properties,
                    START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " apiUrl=" + _apiUrl
                            + " proxy=" + proxyName + " upstream=" + _upstream + " listen=" + _bootstrapServers
                            + " bootstrapServers=" + _bootstrapServers + " proxyCreated=" + created + " serverStarted="
                            + (server != null));
        } catch (Exception ex) {
            // Undo everything this call put in motion before the deployment is told about it.
            _started.set(false);
            _client = null;
            _proxy = null;
            _createdProxy.set(false);
            _serverProcess = null;
            _bootstrapServers = "not-started";
            _upstream = "not-started";
            _apiUrl = "not-started";
            undo(proxy, created, server);
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot start the chaos proxy on "
                    + listen + " in front of " + upstreamOf(properties), ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED listen=" + listen + ' ' + ex);
            throw new IllegalStateException("cannot start the ToxiProxy chaos proxy " + proxyName + " on " + listen,
                    ex);
        }
    }

    /**
     * Takes the chaos proxy away again: the proxy this extension created is deleted from the server - with its toxics,
     * which is what makes the next {@code start()} begin from a clean proxy - and the server this extension started is
     * stopped. A proxy that already existed on the server is left where it is, and repeated calls, and a call that
     * never started a proxy, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var proxy = _proxy;
        final var created = _createdProxy.get();
        final var server = _serverProcess;
        final var properties = _configuration;
        _client = null;
        _proxy = null;
        _createdProxy.set(false);
        _serverProcess = null;
        _started.set(false);
        _bootstrapServers = "not-started";
        _upstream = "not-started";
        _apiUrl = "not-started";
        if (proxy == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no ToxiProxy chaos proxy was running");
            return;
        }
        final var endpoint = listenOf(proxy);
        undo(proxy, created, server);
        write(properties,
                STOP_MARKER + " " + getClass().getName() + " listen=" + endpoint + " proxyDeleted=" + created);
    }

    /**
     * The {@code bootstrap.servers} value of the running proxy, {@code host:port}: what a chaotic client of the
     * deployment puts into {@link AdminClientConfig#BOOTSTRAP_SERVERS_CONFIG}, and the endpoint {@link #producer()},
     * {@link #consumer(String, String...)} and {@link #admin()} use. With the pairing the data-plane note of the class
     * javadoc describes, every connection of those clients - the metadata fetch and the record traffic alike - goes
     * through the proxy and sees its toxics.
     */
    public String bootstrapServers() {
        return _bootstrapServers;
    }

    /** The {@code host:port} the proxy forwards to: the endpoint of the broker behind it. */
    public String upstream() {
        return _upstream;
    }

    /** The {@code http://host:port} of the ToxiProxy server API, for {@link #client()} and an assertion. */
    public String apiUrl() {
        return _apiUrl;
    }

    /**
     * The client of the ToxiProxy server API: {@code getProxies()}, {@code version()} and everything else the client of
     * {@code toxiproxy-java} offers. The toxics of the proxy itself are one call away:
     * {@code proxy().toxics().latency("slow", ToxicDirection.DOWNSTREAM, 500)}.
     */
    public ToxiproxyClient client() {
        requireStarted();
        return _client;
    }

    /** The proxy in front of the broker: its toxics, its enabled state, its endpoints. */
    public Proxy proxy() {
        requireStarted();
        return _proxy;
    }

    /** The name of the proxy in front of the broker, {@value #DEFAULT_PROXY_NAME} when the configuration names none. */
    public String getProxyName() {
        return _proxy == null ? _configuration.getProperty(PROXY_NAME_PROPERTY, DEFAULT_PROXY_NAME) : _proxy.getName();
    }

    /**
     * The client properties of the chaotic path to the broker: {@code bootstrap.servers} is the listen endpoint of the
     * proxy. They are the properties of a client of the deployment - a producer adds its serializers to a copy of them,
     * a consumer adds its group, see {@link #producerProperties()} and {@link #consumerProperties(String)}.
     */
    public Properties clientProperties() {
        requireStarted();
        final var properties = new Properties();
        properties.setProperty(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, _bootstrapServers);
        properties.setProperty(AdminClientConfig.CLIENT_ID_CONFIG, "test-bootable-kafka-toxiproxy");
        return properties;
    }

    /** {@link #clientProperties()} plus the String serializers of {@link #producer()}. */
    public Properties producerProperties() {
        final var properties = clientProperties();
        properties.setProperty(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.setProperty(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.setProperty(ProducerConfig.CLIENT_ID_CONFIG, "test-bootable-toxiproxy-producer");
        return properties;
    }

    /**
     * {@link #clientProperties()} plus the group, the String deserializers and {@code earliest} of
     * {@link #consumer(String, String...)}.
     */
    public Properties consumerProperties(final String groupId) {
        final var properties = clientProperties();
        properties.setProperty(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        properties.setProperty(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.setProperty(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.setProperty(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.setProperty(ConsumerConfig.CLIENT_ID_CONFIG, "test-bootable-toxiproxy-consumer-" + groupId);
        return properties;
    }

    /** A producer talking to the broker through the proxy, as any chaotic client of the deployment gets it. */
    public KafkaProducer<String, String> producer() {
        return new KafkaProducer<>(producerProperties());
    }

    /**
     * A consumer of {@code groupId}, subscribed to {@code topics}, reading from the beginning of them through the
     * proxy.
     */
    public KafkaConsumer<String, String> consumer(final String groupId, final String... topics) {
        final var consumer = new KafkaConsumer<String, String>(consumerProperties(groupId));
        consumer.subscribe(List.of(topics));
        return consumer;
    }

    /** An {@link Admin} client of the broker through the proxy. The caller closes it. */
    public Admin admin() {
        return Admin.create(clientProperties());
    }

    /** {@code true} between {@code start()} and {@code stop()}. */
    public boolean isStarted() {
        return _started.get();
    }

    /** How often {@link #start(Properties)} was called, including repeated and failed calls. */
    public int getStartCount() {
        return _startCount.get();
    }

    private void requireStarted() {
        if (!_started.get() || _client == null || _proxy == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no ToxiProxy chaos proxy running; start() it before using it");
        }
    }

    /**
     * The client of the ToxiProxy server API, and - when this call had to start the server itself - the process of it:
     * a server that already answers on {@code host:port} is used as it is, one that does not is started from
     * {@value #EXECUTABLE_PROPERTY} and waited for, and neither when the configuration names no binary.
     */
    private static Connected connect(final String host, final int port, final String executable)
            throws IOException, InterruptedException {
        final var client = new ToxiproxyClient(host, port);
        try {
            client.version();
            return new Connected(client, null);
        } catch (IOException ex) {
            // Nothing answers on the API address: the only other option is a server this extension starts.
            if (executable.isBlank()) {
                throw new IllegalStateException("no ToxiProxy server answers on http://" + host + ':' + port
                        + "; run a toxiproxy-server there, or name a binary with " + EXECUTABLE_PROPERTY, ex);
            }
            return startServer(client, host, port, executable);
        }
    }

    /**
     * Starts a ToxiProxy server from {@code executable} and waits until its API answers. The output of the server is
     * drained into the log of this JVM at {@code FINE}, the same way the Kafka formatter's lines are.
     */
    private static Connected startServer(final ToxiproxyClient client, final String host, final int port,
            final String executable) throws IOException, InterruptedException {
        final var process = new ProcessBuilder(executable, "-host", host, "-port", Integer.toString(port));
        // The server logs to standard error; one pipe for both, drained below, so neither of them can block the
        // server on a full pipe buffer.
        process.redirectErrorStream(true);
        final Process server = process.start();
        drain(server);
        final var deadline = System.currentTimeMillis() + SERVER_READY_TIMEOUT_MS;
        while (true) {
            try {
                client.version();
                _LOGGER.info(START_MARKER + " started a ToxiProxy server from " + executable + " on " + host + ':'
                        + port + " (pid " + server.pid() + ')');
                return new Connected(client, server);
            } catch (IOException ex) {
                if (!server.isAlive()) {
                    throw new IllegalStateException("the ToxiProxy server " + executable + " exited with "
                            + server.exitValue() + " before its API answered on " + host + ':' + port, ex);
                }
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("the ToxiProxy server " + executable + " does not answer on " + host
                            + ':' + port + " within " + SERVER_READY_TIMEOUT_MS + " ms", ex);
                }
                Thread.sleep(SERVER_READY_POLL_MS);
            }
        }
    }

    /** Drains the output pipe of a server process into the log, so a chatty server cannot block on a full pipe. */
    private static void drain(final Process server) {
        final var thread = new Thread(() -> {
            try (final var reader = new BufferedReader(
                    new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    _LOGGER.log(Level.FINE, line);
                }
            } catch (IOException ex) {
                // The process is gone and its pipe ends with it; there is nothing left to read.
                _LOGGER.log(Level.FINE, "draining the output of the ToxiProxy server reported " + ex, ex);
            }
        }, "toxiproxy-server-output");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * The upstream of the proxy: the {@code host:port} of {@value #UPSTREAM_PROPERTY} when the configuration names one,
     * the listen endpoint of the broker of the deployment otherwise - the CDI extension starts the Kafka extension
     * before this one, so its reported port is the port that is listening.
     */
    private String resolveUpstream(final Properties properties) {
        final var configured = properties.getProperty(UPSTREAM_PROPERTY, "").trim();
        if (!configured.isEmpty()) {
            final var colon = configured.lastIndexOf(':');
            if (colon <= 0 || colon == configured.length() - 1) {
                throw new IllegalArgumentException(
                        UPSTREAM_PROPERTY + '=' + configured + " is not a host:port endpoint");
            }
            try {
                Integer.parseInt(configured.substring(colon + 1));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException(UPSTREAM_PROPERTY + '=' + configured + " has no port number", ex);
            }
            return configured;
        }
        final var kafka = _kafka;
        if (kafka != null && kafka.isStarted()) {
            return kafka.getListenAddress().getHostAddress() + ':' + kafka.getListenPort();
        }
        throw new IllegalStateException("no upstream for the chaos proxy: the Kafka broker of this deployment is not "
                + "running (add the test-bootable-library-kafka extension to the deployment, or name one with "
                + UPSTREAM_PROPERTY + "=host:port)");
    }

    /** The configured upstream for a failure message, which must not resolve one to report its failure. */
    private String upstreamOf(final Properties properties) {
        return properties.getProperty(UPSTREAM_PROPERTY, "the broker of this deployment");
    }

    /**
     * Undoes what a {@code start()} that failed, or a {@code stop()}, put in motion: the proxy is deleted when this
     * extension created it, the server process is stopped when this extension started it. Both steps swallow what they
     * report - a proxy that cannot be deleted, or a server that does not react to SIGTERM, must not keep a failed
     * {@code start()} or a {@code stop()} from finishing.
     */
    private static void undo(final Proxy proxy, final boolean created, final Process server) {
        if (proxy != null && created) {
            try {
                proxy.delete();
            } catch (IOException | RuntimeException | Error ex) {
                _LOGGER.log(Level.WARNING, STOP_MARKER + " deleting the chaos proxy reported " + ex, ex);
            }
        }
        if (server != null) {
            try {
                server.destroy();
                if (!server.waitFor(5, TimeUnit.SECONDS)) {
                    server.destroyForcibly();
                }
            } catch (RuntimeException | Error | InterruptedException ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                _LOGGER.log(Level.WARNING, STOP_MARKER + " stopping the ToxiProxy server reported " + ex, ex);
            }
        }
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
            // the proxy owns the content of the file, so a test never has to delete it. Deleting it from a test JVM
            // cannot be synchronised with the server JVM, which writes its STARTED marker as part of the deployment.
            final var firstWrite = _markerFileFresh.compareAndSet(false, true);
            Files.writeString(path, marker + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    firstWrite ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot write " + marker + " to " + path, ex);
        }
    }

    /**
     * The client of the API a {@link #connect(String, int, String)} established, and the server process when it started
     * one.
     */
    private record Connected(ToxiproxyClient client, Process server) {
    }

    /**
     * The listen endpoint a proxy reports, for the failure path where the proxy object is gone but its endpoint is not.
     */
    private static String listenOf(final Proxy proxy) {
        try {
            return proxy.getListen();
        } catch (RuntimeException ex) {
            return "not-reported";
        }
    }
}
