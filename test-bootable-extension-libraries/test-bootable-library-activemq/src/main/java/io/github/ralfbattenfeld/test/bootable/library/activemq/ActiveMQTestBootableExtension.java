package io.github.ralfbattenfeld.test.bootable.library.activemq;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.jms.Connection;
import jakarta.jms.JMSException;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.broker.BrokerService;
import org.apache.activemq.command.ActiveMQDestination;
import org.apache.activemq.command.ActiveMQQueue;
import org.apache.activemq.command.ActiveMQTopic;

/**
 * ActiveMQ {@link ITestBootableExtension}: {@code start()} brings up a real Apache ActiveMQ broker in the JVM that
 * carries this library - a {@link BrokerService} with a TCP transport connector - and {@code stop()} shuts that broker
 * down again. ActiveMQ {@value #ACTIVEMQ_VERSION_NOTE} needs no external process and no container: the broker runs in
 * the JVM of the deployment, so the deployment under test gets a JMS endpoint whose lifetime is exactly the lifetime of
 * the deployment, and it talks to it with the real client - {@link ActiveMQConnectionFactory}, a {@link Connection}, a
 * producer and a consumer - over a real socket, which is the point. Nothing here mocks a broker: the queues, the
 * topics, the dispatch and the connection handling are the ones of the broker this extension started.
 * <p>
 * The broker is non-persistent ({@code persistent=false}): no journal directory, no data on disk - the messages of a
 * test live with the test, and a shut down broker takes them with it. The fixture destinations of
 * {@link #QUEUES_PROPERTY} and {@link #TOPICS_PROPERTY} are created by the broker on start-up, so the first line of the
 * first test can send to them.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker reports the effective configuration (
 * {@value #START_MARKER} carries the broker url, the broker name and the fixture destinations), so a test asserts on
 * the broker it is really talking to.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the
 * broker with {@code @BootableExtension(jvmArgs = "-Dtest.bootable.activemq.queues=orders,shipments")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port of the transport connector, {@value #DEFAULT_PORT} (the default) lets the
 * operating system pick a free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #ADDRESS_PROPERTY} - the host of the connector and of {@link #brokerUrl()}, {@value #DEFAULT_ADDRESS} by
 * default,</li>
 * <li>{@value #NAME_PROPERTY} - the broker name, {@value #DEFAULT_BROKER_NAME} by default;</li>
 * <li>{@value #QUEUES_PROPERTY} - queue names, separated by {@code ,}, created by the broker before {@code start()}
 * returns,</li>
 * <li>{@value #TOPICS_PROPERTY} - topic names, separated by {@code ,}, created by the broker before {@code start()}
 * returns,</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to.</li>
 * </ul>
 * <p>
 * Reachability: the connector binds {@link #DEFAULT_ADDRESS}, so the broker serves the tests of its own host and
 * nothing on the network.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down.
 */
@ApplicationScoped
public class ActiveMQTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the broker url, the name and the fixture destinations. */
    public static final String START_MARKER = "TEST-BOOTABLE-ACTIVEMQ-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-ACTIVEMQ-STOPPED";

    /** Port of the transport connector; {@link #DEFAULT_PORT} lets the operating system pick a free one. */
    public static final String PORT_PROPERTY = "activemq.port";

    /** Host of the connector and of {@link #brokerUrl()}; see the note on the reachability above. */
    public static final String ADDRESS_PROPERTY = "activemq.address";

    /** The broker name, the one the broker logs and the shutdown hook of the broker reports. */
    public static final String NAME_PROPERTY = "activemq.name";

    /** Queue names, separated by {@code ,}, created by the broker on start. */
    public static final String QUEUES_PROPERTY = "activemq.queues";

    /** Topic names, separated by {@code ,}, created by the broker on start. */
    public static final String TOPICS_PROPERTY = "activemq.topics";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module and in
     * the other library modules: one {@code jvmArgs} string configures them all, and the file then shows the whole
     * start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Letting the operating system pick the port is the default; the bound port is read from the connector. */
    public static final int DEFAULT_PORT = 0;

    /** Loopback, not a wildcard: the broker of a test serves the tests of its own host. */
    public static final String DEFAULT_ADDRESS = "127.0.0.1";

    /** Broker name used when the configuration names none. */
    public static final String DEFAULT_BROKER_NAME = "test-bootable-activemq";

    /** Note on the ActiveMQ version the behaviour documented in the class javadoc was verified against. */
    static final String ACTIVEMQ_VERSION_NOTE = "6.4.0";

    private static final Logger _LOGGER = Logger.getLogger(ActiveMQTestBootableExtension.class.getName());

    /** The running broker, {@code null} between {@code stop()} and the next {@code start()}. */
    private volatile BrokerService _broker;

    private final AtomicBoolean _started = new AtomicBoolean();

    private volatile InetAddress _listenAddress;

    private volatile int _listenPort;

    private volatile String _brokerName = DEFAULT_BROKER_NAME;

    /** The queue names of {@link #QUEUES_PROPERTY}, in configuration order. */
    private volatile List<String> _queues = List.of();

    /** The topic names of {@link #TOPICS_PROPERTY}, in configuration order. */
    private volatile List<String> _topics = List.of();

    /**
     * The {@code Properties} of the {@link #start(Properties)} call that started the running broker: {@code stop()}
     * reads {@link #MARKER_FILE_PROPERTY} from them, because the configuration of the shutdown is the configuration
     * this broker was started with - the JVM system properties of a bootable JAR are not what configured it.
     */
    private volatile Properties _configuration = new Properties();

    /** How often {@link #start(Properties)} was called, however it went. */
    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    /**
     * Starts the broker: a broker that is already running is reported and left alone, so calling {@code start()} twice
     * does not put a second listener on the port and does not reset the destinations and messages of the running
     * broker.
     * <p>
     * When this method returns, the broker listens, the fixture queues and topics of {@link #QUEUES_PROPERTY} and
     * {@link #TOPICS_PROPERTY} exist, and {@link #brokerUrl()} reports the endpoint a client of the deployment uses.
     * Any failure of that shuts the broker down again, reports itself in the marker file and throws, so no deployment
     * ever sees a broker that is half up.
     *
     * @throws IllegalStateException
     *             when the broker cannot bind its port or cannot start
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_broker != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already running on " + brokerUrl());
            return;
        }
        _configuration = properties;
        _brokerName = properties.getProperty(NAME_PROPERTY, DEFAULT_BROKER_NAME);
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        final var queues = split(properties.getProperty(QUEUES_PROPERTY));
        final var topics = split(properties.getProperty(TOPICS_PROPERTY));
        _queues = queues;
        _topics = topics;
        BrokerService broker = null;
        try {
            _listenAddress = InetAddress.getByName(properties.getProperty(ADDRESS_PROPERTY, DEFAULT_ADDRESS));
            broker = new BrokerService();
            broker.setBrokerName(_brokerName);
            // The broker of a test keeps nothing on disk: no journal, no data directory, and the messages of a test
            // live with the test that sent them.
            broker.setPersistent(false);
            final var destinations = new ArrayList<ActiveMQDestination>();
            for (final var queue : queues) {
                destinations.add(new ActiveMQQueue(queue));
            }
            for (final var topic : topics) {
                destinations.add(new ActiveMQTopic(topic));
            }
            if (!destinations.isEmpty()) {
                // The broker creates them as part of its start-up, so the first send of the first test finds them.
                broker.setDestinations(destinations.toArray(new ActiveMQDestination[0]));
            }
            final var connector = broker.addConnector("tcp://" + _listenAddress.getHostAddress() + ':' + port);
            broker.start();
            _broker = broker;
            // With port 0 configured, this is the port the operating system gave the connector; the connector's
            // connect uri is corrected to it as part of the bind.
            _listenPort = connector.getServer().getConnectURI().getPort();
            _started.set(true);
            write(properties,
                    START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " brokerUrl="
                            + brokerUrl() + " name=" + _brokerName + " persistent=false queues=" + queues + " topics="
                            + topics);
        } catch (Exception ex) {
            // BrokerService.start() declares Exception, so this is the honest catch: anything of the broker start-up
            // that failed, and the broker is taken down again before the deployment is told about it.
            _broker = null;
            _started.set(false);
            shutdown(broker);
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot start on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start the ActiveMQ broker on port " + port, ex);
        }
    }

    /**
     * Shuts the broker down: the transport connector is closed by the broker, so no client can reach the endpoint any
     * more, and the non-persistent broker takes its destinations and messages with it. Repeated calls, and a call that
     * never started a broker, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var broker = _broker;
        final var properties = _configuration;
        _broker = null;
        _started.set(false);
        if (broker == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no ActiveMQ broker was running");
            return;
        }
        final var endpoint = brokerUrl();
        shutdown(broker);
        write(properties, STOP_MARKER + " " + getClass().getName() + " brokerUrl=" + endpoint);
    }

    /**
     * The {@code brokerURL} of the running broker, {@code tcp://host:port}: what a client of the deployment puts into
     * the constructor of an {@link ActiveMQConnectionFactory}, and the endpoint {@link #connection()},
     * {@link #send(String, String)}, {@link #publish(String, String)} and {@link #receive(String, long)} use.
     */
    public String brokerUrl() {
        final var address = _listenAddress;
        return address == null ? "tcp://not-started" : "tcp://" + address.getHostAddress() + ':' + _listenPort;
    }

    /**
     * An {@link ActiveMQConnectionFactory} of the running broker: the client side of the deployment - a connection of
     * the deployment is built from it, exactly as a client of a bootable JAR builds one.
     */
    public ActiveMQConnectionFactory connectionFactory() {
        requireBroker();
        return new ActiveMQConnectionFactory(brokerUrl());
    }

    /**
     * A started {@link Connection} of the running broker; the caller closes it. Started, because a consumer of the
     * connection receives messages only on a started connection, and {@code start()} costs a producer nothing.
     */
    public Connection connection() throws JMSException {
        requireBroker();
        final var connection = connectionFactory().createConnection();
        connection.start();
        return connection;
    }

    /**
     * Sends {@code body} as a {@link TextMessage} to the queue {@code queueName} of the running broker, on a connection
     * of its own that is closed again: the one-liner a test wants to put a message on the endpoint of the deployment.
     */
    public void send(final String queueName, final String body) throws JMSException {
        try (final var connection = connection();
                final var session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            session.createProducer(new ActiveMQQueue(queueName)).send(session.createTextMessage(body));
        }
    }

    /**
     * Publishes {@code body} as a {@link TextMessage} to the topic {@code topicName} of the running broker, on a
     * connection of its own that is closed again.
     */
    public void publish(final String topicName, final String body) throws JMSException {
        try (final var connection = connection();
                final var session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            session.createProducer(new ActiveMQTopic(topicName)).send(session.createTextMessage(body));
        }
    }

    /**
     * The next {@link TextMessage} of the queue {@code queueName} of the running broker, waiting up to
     * {@code timeoutMillis} for it; {@code null} on a timeout, and when the next message is not a text message. The
     * message is acknowledged with the session it is received on, so a repeated call reads the next one.
     */
    public TextMessage receive(final String queueName, final long timeoutMillis) throws JMSException {
        try (final var connection = connection();
                final var session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            final var message = session.createConsumer(new ActiveMQQueue(queueName)).receive(timeoutMillis);
            return message instanceof TextMessage text ? text : null;
        }
    }

    /** The running broker, for the assertions a client cannot do; see {@link BrokerService}. */
    public BrokerService broker() {
        return requireBroker();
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
     * The port of the transport connector - with {@link #DEFAULT_PORT} configured, the free port the operating system
     * picked, which is why a test reads its endpoint here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /** The address the transport connector is bound to. */
    public InetAddress getListenAddress() {
        return _listenAddress;
    }

    /** The broker name of the running broker, the one of {@link #NAME_PROPERTY}. */
    public String getBrokerName() {
        return _brokerName;
    }

    /** The queue names of {@link #QUEUES_PROPERTY}, in configuration order. */
    public List<String> getQueues() {
        return _queues;
    }

    /** The topic names of {@link #TOPICS_PROPERTY}, in configuration order. */
    public List<String> getTopics() {
        return _topics;
    }

    private BrokerService requireBroker() {
        final var broker = _broker;
        if (broker == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no ActiveMQ broker running; start() it before using it");
        }
        return broker;
    }

    /**
     * Shuts the broker down, swallowing what it reports: a broker that cannot finish its stop must not keep the JVM of
     * a test alive.
     */
    private static void shutdown(final BrokerService broker) {
        if (broker != null) {
            try {
                broker.stop();
            } catch (Exception ex) {
                _LOGGER.log(Level.WARNING, STOP_MARKER + " the broker stop reported " + ex, ex);
            }
        }
    }

    /** The comma-separated names of a configuration value, trimmed, in configuration order. */
    private static List<String> split(final String value) {
        final var names = new ArrayList<String>();
        for (final var name : value == null ? new String[0] : value.split(",")) {
            if (!name.isBlank()) {
                names.add(name.trim());
            }
        }
        return List.copyOf(names);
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
            // the broker owns the content of the file, so a test never has to delete it. Deleting it from a test JVM
            // cannot be synchronised with the server JVM, which writes its STARTED marker as part of the deployment.
            final var firstWrite = _markerFileFresh.compareAndSet(false, true);
            Files.writeString(path, marker + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    firstWrite ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot write " + marker + " to " + path, ex);
        }
    }
}
