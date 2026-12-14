package io.github.ralfbattenfeld.test.bootable.library.kafka;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import kafka.server.BrokerServer;
import kafka.server.ControllerServer;
import kafka.server.KafkaConfig;
import kafka.server.KafkaRaftServer;
import kafka.server.Server;
import kafka.server.SharedServer;
import kafka.server.StandardFaultHandlerFactory;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.metrics.Metrics;
import org.apache.kafka.common.network.ListenerName;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.Time;
import org.apache.kafka.common.utils.internals.AppInfoParser;
import org.apache.kafka.metadata.storage.Formatter;
import org.apache.kafka.raft.QuorumConfig;
import org.apache.kafka.server.ServerSocketFactory;
import org.apache.kafka.server.common.MetadataVersion;
import org.slf4j.LoggerFactory;

/**
 * Kafka {@link ITestBootableExtension}: {@code start()} brings up a real Kafka broker in the JVM that carries this
 * library - the {@link SharedServer} + {@link ControllerServer} + {@link BrokerServer} trio {@code kafka.Kafka} itself
 * builds from a {@link KafkaConfig}, in KRaft mode - and {@code stop()} shuts that broker down again. Kafka
 * {@value #KAFKA_VERSION_NOTE} is KRaft only, so there is no ZooKeeper, no external process, no container and nothing
 * to install: the deployment under test gets a Kafka endpoint whose lifetime is exactly the lifetime of the deployment,
 * and it talks to it with the real client - {@link KafkaProducer}, {@link KafkaConsumer}, {@link Admin} - over a real
 * socket, which is the point. Nothing here mocks a broker: the producer, the consumer, the group coordinator, the topic
 * leader election and the log on disk are the ones of the broker this extension started.
 * <p>
 * The node is a single-node cluster with {@code process.roles=broker,controller}: one JVM, one node id, the Raft quorum
 * of one voter. That is the smallest shape Kafka accepts, and the one a test of a deployment needs - the fixture topics
 * exist and have a leader before {@code start()} returns, so the first line of the first test can produce to them.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker reports the effective configuration (
 * {@value #START_MARKER} carries the bootstrap servers, the controller endpoint, the cluster id and the topics), so a
 * test asserts on the broker it is really talking to.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the
 * broker with
 * {@code @BootableExtension(jvmArgs = "-Dtest.bootable.kafka.port=19092 -Dtest.bootable.kafka.topics=orders,shipments")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port of the client listener ({@value #LISTENER_NAME}), {@value #DEFAULT_PORT} (the
 * default) lets the operating system pick a free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #CONTROLLER_PORT_PROPERTY} - the port of the controller listener ({@value #CONTROLLER_LISTENER_NAME}),
 * {@value #DEFAULT_CONTROLLER_PORT} (the default) picks a free one; see the note on the ports below,</li>
 * <li>{@value #ADDRESS_PROPERTY} - the host of both listeners and of {@link #bootstrapServers()},
 * {@value #DEFAULT_ADDRESS} by default,</li>
 * <li>{@value #NODE_ID_PROPERTY} - the node id, and with it the broker id, of the single node,
 * {@value #DEFAULT_NODE_ID} by default,</li>
 * <li>{@value #CLUSTER_ID_PROPERTY} - the id the storage gets when this extension formats it; a new random {@link Uuid}
 * by default, see {@link #getClusterId()} for the id in effect,</li>
 * <li>{@value #BASE_DIR_PROPERTY} - the directory of the log directories, {@value #DEFAULT_BASE_DIR} by default,
 * resolved against the working directory of the JVM that starts (the module base directory of a test),</li>
 * <li>{@value #TOPICS_PROPERTY} - topic names, separated by {@code ,}, created and led before {@code start()}
 * returns,</li>
 * <li>{@value #AUTO_CREATE_PROPERTY} - {@code auto.create.topics.enable} of the broker, {@code true} by default,</li>
 * <li>{@value #BROKER_CONFIG_PROPERTY} - broker settings the extension does not set itself, as {@code key=value} pairs
 * separated by {@code ;}, e.g. {@code log.segment.bytes=10485760;num.partitions=3},</li>
 * <li>{@value #CONFIG_FILE_PROPERTY} - a properties file with the same kind of broker settings, winning over
 * {@value #BROKER_CONFIG_PROPERTY},</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to.</li>
 * </ul>
 * <p>
 * Ports: the client listener is a listener of the broker, and Kafka binds port 0 and then corrects the advertised
 * endpoint of that listener to the port it bound ({@code BrokerServer} runs
 * {@code ListenerInfo.withEphemeralPortsCorrected}). The default is therefore a real ephemeral port: nothing is
 * listening on 9092, and {@link #bootstrapServers()} reports the endpoint the clients are told to use. The controller
 * port cannot be ephemeral, because it is written into {@code controller.quorum.voters} - a static address the node
 * dials. So the extension picks a free port for it by binding it once, reading it and closing the socket again, which
 * is a race with any other process on the host: a fixed {@value #CONTROLLER_PORT_PROPERTY} removes it, and a broker
 * that cannot bind the picked port fails in {@code start()} with that in the marker file.
 * <p>
 * Storage: the log directories of a KRaft node have to be formatted before the node can start, so {@code start()}
 * formats them with the {@link Formatter} of Kafka (the same one {@code kafka-storage.sh} runs) when
 * {@code <baseDir>/<metadata>/meta.properties} is missing, and leaves them alone when it is there - the node then joins
 * the cluster that is already in the directory, with its topics, its data and its cluster id. That is the H2 behaviour
 * of this project: shut the server down, start the next deployment on the same directory, and the data of the previous
 * run is still there.
 * <p>
 * Reachability: both listeners bind {@link #DEFAULT_ADDRESS}, so the broker serves the tests of its own host and
 * nothing on the network; {@code advertised.listeners} of Kafka refuses a wildcard host anyway.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down.
 */
@ApplicationScoped
public class KafkaTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the endpoint, the cluster id and the topics in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-KAFKA-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-KAFKA-STOPPED";

    /** Name of the client listener of the broker, the one {@link #bootstrapServers()} reports. */
    public static final String LISTENER_NAME = "PLAINTEXT";

    /** Name of the KRaft controller listener, internal to the node and never used by a client. */
    public static final String CONTROLLER_LISTENER_NAME = "CONTROLLER";

    /** Client port to listen on; see {@link #start(Properties)}. */
    public static final String PORT_PROPERTY = "kafka.port";

    /** Controller (Raft) port; see {@link #start(Properties)} and the note on the ports in the class javadoc. */
    public static final String CONTROLLER_PORT_PROPERTY = "kafka.controllerPort";

    /** Host of both listeners and of {@link #bootstrapServers()}. */
    public static final String ADDRESS_PROPERTY = "kafka.address";

    /** Node id of the single node, used as its broker id as well. */
    public static final String NODE_ID_PROPERTY = "kafka.nodeId";

    /** Cluster id the storage gets when this extension formats it. */
    public static final String CLUSTER_ID_PROPERTY = "kafka.clusterId";

    /** Directory of the log directories of the node, absolute once resolved. */
    public static final String BASE_DIR_PROPERTY = "kafka.baseDir";

    /** Topic names, separated by {@code ,}, created and led by {@link #start(Properties)}. */
    public static final String TOPICS_PROPERTY = "kafka.topics";

    /** {@code auto.create.topics.enable} of the broker; {@code true} by default. */
    public static final String AUTO_CREATE_PROPERTY = "kafka.autoCreateTopics";

    /**
     * Broker settings of {@link #start(Properties)} that are not one of the keys above, as {@code key=value;} pairs.
     */
    public static final String BROKER_CONFIG_PROPERTY = "kafka.brokerConfig";

    /** Properties file with broker settings, winning over {@link #BROKER_CONFIG_PROPERTY}. */
    public static final String CONFIG_FILE_PROPERTY = "kafka.configFile";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module and in
     * the other library modules: one {@code jvmArgs} string configures them all, and the file then shows the whole
     * start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Letting the operating system pick the client port is the default; see the class javadoc on the ports. */
    public static final int DEFAULT_PORT = 0;

    /** Same for the controller port, which the extension allocates itself; see the class javadoc on the ports. */
    public static final int DEFAULT_CONTROLLER_PORT = 0;

    /** Loopback, not a wildcard: the broker of a test serves the tests of its own host. */
    public static final String DEFAULT_ADDRESS = "127.0.0.1";

    /** Node id used when the configuration names none. */
    public static final int DEFAULT_NODE_ID = 1;

    /** Directory of the log directories when the configuration names none, inside the working directory. */
    public static final String DEFAULT_BASE_DIR = "target/kafka";

    /** {@code auto.create.topics.enable} used when the configuration names none. */
    public static final boolean DEFAULT_AUTO_CREATE_TOPICS = true;

    /** Subdirectory of {@link #BASE_DIR_PROPERTY} that holds the KRaft metadata (the Raft log of the cluster). */
    public static final String METADATA_DIRECTORY = "metadata";

    /** Subdirectory of {@link #BASE_DIR_PROPERTY} that holds the partition logs of the broker. */
    public static final String LOGS_DIRECTORY = "logs";

    /** Name of the file that marks a log directory as formatted, in each of them. */
    public static final String META_PROPERTIES_FILE = "meta.properties";

    /** Note on the Kafka version the behaviour documented in the class javadoc was verified against. */
    static final String KAFKA_VERSION_NOTE = "4.4.0";

    /**
     * How long {@link #start(Properties)} waits for a fixture topic to exist and to have a leader for every partition.
     */
    static final int TOPIC_READY_TIMEOUT_MS = 30_000;

    /** Poll interval of that wait. */
    static final int TOPIC_READY_POLL_MS = 200;

    private static final Logger _LOGGER = Logger.getLogger(KafkaTestBootableExtension.class.getName());

    /** The running broker, {@code null} between {@code stop()} and the next {@code start()}. */
    private volatile BrokerServer _broker;

    /** The controller of the running node; shut down after the broker, as {@code KafkaRaftServer} does. */
    private volatile ControllerServer _controller;

    /** The metrics registry of the running node, closed with it. */
    private volatile Metrics _metrics;

    private final AtomicBoolean _started = new AtomicBoolean();

    private volatile InetAddress _listenAddress;

    private volatile int _listenPort;

    private volatile int _controllerPort;

    private volatile Path _baseDir;

    private volatile String _clusterId = "";

    private volatile int _nodeId = DEFAULT_NODE_ID;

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
     * Starts the broker: a node that is already running is reported and left alone, so calling {@code start()} twice
     * does not put a second listener on the port and does not reset the topics and data of the running node.
     * <p>
     * When this method returns, the node listens, the cluster is up (the controller has a quorum of one and has elected
     * itself), the fixture topics of {@link #TOPICS_PROPERTY} exist with a leader for every partition, and
     * {@link #bootstrapServers()} reports the endpoint a client of the deployment uses. Any failure of that shuts the
     * node down again, reports itself in the marker file and throws, so no deployment ever sees a broker that is half
     * up.
     *
     * @throws IllegalStateException
     *             when the storage cannot be formatted, the node cannot bind its ports, the controller does not come up
     *             or a fixture topic does not get a leader
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_broker != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already running on " + bootstrapServers());
            return;
        }
        _configuration = properties;
        _nodeId = intProperty(properties, NODE_ID_PROPERTY, DEFAULT_NODE_ID);
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        final var configuredControllerPort = intProperty(properties, CONTROLLER_PORT_PROPERTY, DEFAULT_CONTROLLER_PORT);
        final var requestedClusterId = properties.getProperty(CLUSTER_ID_PROPERTY, Uuid.randomUuid().toString());
        final var configuredTopics = properties.getProperty(TOPICS_PROPERTY);
        final var topics = new ArrayList<String>();
        for (final var topic : configuredTopics == null ? new String[0] : configuredTopics.split(",")) {
            if (!topic.isBlank()) {
                topics.add(topic.trim());
            }
        }
        _topics = List.copyOf(topics);
        BrokerServer broker = null;
        ControllerServer controller = null;
        Metrics metrics = null;
        var formatted = false;
        try {
            _listenAddress = InetAddress.getByName(properties.getProperty(ADDRESS_PROPERTY, DEFAULT_ADDRESS));
            _baseDir = Path.of(properties.getProperty(BASE_DIR_PROPERTY, DEFAULT_BASE_DIR)).toAbsolutePath();
            final var metadataDir = _baseDir.resolve(METADATA_DIRECTORY);
            final var logsDir = _baseDir.resolve(LOGS_DIRECTORY);
            Files.createDirectories(metadataDir);
            Files.createDirectories(logsDir);
            // The controller endpoint goes into controller.quorum.voters, which the node dials, so it has to be a
            // bound port, not port 0; see the class javadoc on the ports.
            _controllerPort = configuredControllerPort == 0 ? freePort(_listenAddress) : configuredControllerPort;
            _clusterId = requestedClusterId;
            final var configuration = brokerProperties(properties, port, _controllerPort, metadataDir, logsDir);
            final var config = KafkaConfig.fromProps(configuration);
            // A directory that carries meta.properties belongs to a cluster already: joining it keeps its topics,
            // its records and its cluster id, which is the point of a storage directory under the target directory.
            formatted = format(metadataDir, logsDir, _nodeId, requestedClusterId);
            // The same initialisation KafkaRaftServer.startup() does: load and verify meta.properties, give every
            // directory an id, and read the bootstrap metadata the formatter wrote.
            final var initialized = KafkaRaftServer.initializeLogDirs(config,
                    LoggerFactory.getLogger(KafkaTestBootableExtension.class.getName()), START_MARKER + ' ');
            final var ensemble = initialized._1();
            final var bootstrapMetadata = initialized._2();
            // the cluster id of the directory wins over the configured one, so report the one in effect
            _clusterId = ensemble.clusterId().orElse(requestedClusterId);
            metrics = Server.initializeMetrics(config, Time.SYSTEM, _clusterId);
            final var sharedServer = new SharedServer(config, ensemble, Time.SYSTEM, metrics,
                    CompletableFuture
                            .completedFuture(QuorumConfig.parseVoterConnections(config.quorumConfig().voters())),
                    QuorumConfig.parseBootstrapServers(config.quorumConfig().bootstrapServers()),
                    new StandardFaultHandlerFactory(), ServerSocketFactory.INSTANCE);
            // The controller first: the broker registers with it, and in combined mode the controller needs the raft
            // endpoints of the node, which its own listener provides.
            controller = new ControllerServer(sharedServer, KafkaRaftServer.configSchema(), bootstrapMetadata);
            controller.startup();
            broker = new BrokerServer(sharedServer);
            broker.startup();
            AppInfoParser.registerAppInfo(Server.MetricsPrefix(), Integer.toString(_nodeId), metrics,
                    Time.SYSTEM.milliseconds());
            _broker = broker;
            _controller = controller;
            _metrics = metrics;
            // With port 0 configured, this is the port the operating system gave the listener; Kafka corrects the
            // advertised endpoint of the listener to it, so clients are told the same number.
            _listenPort = broker.boundPort(new ListenerName(LISTENER_NAME));
            _started.set(true);
            final var partitions = createTopics(topics);
            write(properties,
                    START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " bootstrapServers="
                            + bootstrapServers() + " controllerUrl=" + controllerUrl() + " clusterId=" + _clusterId
                            + " nodeId=" + _nodeId + " baseDir=" + _baseDir + " storageFormatted=" + formatted
                            + " autoCreateTopics=" + properties.getProperty(AUTO_CREATE_PROPERTY, "true") + " topics="
                            + topics + " partitions=" + partitions);
        } catch (Exception ex) {
            // Formatter.run() declares Exception, so this is the honest catch: anything of the Kafka start-up that
            // failed, and the node is taken down again before the deployment is told about it.
            _broker = null;
            _controller = null;
            _metrics = null;
            _started.set(false);
            shutdown(broker, controller, metrics, _nodeId);
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot start on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start the Kafka broker on port " + port, ex);
        }
    }

    /**
     * Shuts the node down: the broker first, then the controller, as {@code KafkaRaftServer} does, because the broker
     * needs the controller for its controlled shutdown. The client listener is closed by the broker, so no client can
     * reach the endpoint any more, and the log directories are left behind in the state a next {@code start()} can
     * join. Repeated calls, and a call that never started a node, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var broker = _broker;
        final var controller = _controller;
        final var metrics = _metrics;
        final var properties = _configuration;
        _broker = null;
        _controller = null;
        _metrics = null;
        _started.set(false);
        if (broker == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no Kafka broker was running");
            return;
        }
        final var endpoint = bootstrapServers();
        shutdown(broker, controller, metrics, _nodeId);
        write(properties, STOP_MARKER + " " + getClass().getName() + " bootstrapServers=" + endpoint);
    }

    /**
     * The {@code bootstrap.servers} value of the running broker, {@code host:port}: what a client of the deployment
     * puts into {@link AdminClientConfig#BOOTSTRAP_SERVERS_CONFIG}, and the endpoint {@link #producer()},
     * {@link #consumer(String, String...)} and {@link #admin()} use.
     */
    public String bootstrapServers() {
        final var address = _listenAddress;
        return address == null ? "not-started" : address.getHostAddress() + ':' + _listenPort;
    }

    /** The endpoint of the client listener as a listener url, for a log line, a marker or an assertion. */
    public String url() {
        final var address = _listenAddress;
        return address == null ? LISTENER_NAME + "://not-started"
                : LISTENER_NAME + "://" + address.getHostAddress() + ':' + _listenPort;
    }

    /** The endpoint of the KRaft controller listener, which no client of the deployment uses. */
    public String controllerUrl() {
        final var address = _listenAddress;
        return address == null ? CONTROLLER_LISTENER_NAME + "://not-started"
                : CONTROLLER_LISTENER_NAME + "://" + address.getHostAddress() + ':' + _controllerPort;
    }

    /**
     * The client properties of the running broker: {@code bootstrap.servers} and a client id naming this node. They are
     * the properties of a client of the deployment - a producer adds its serializers to a copy of them, a consumer adds
     * its group, see {@link #producerProperties()} and {@link #consumerProperties(String)}.
     */
    public Properties clientProperties() {
        requireBroker();
        final var properties = new Properties();
        properties.setProperty(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers());
        properties.setProperty(AdminClientConfig.CLIENT_ID_CONFIG, "test-bootable-kafka-" + _nodeId);
        return properties;
    }

    /** {@link #clientProperties()} plus the String serializers of {@link #producer()}. */
    public Properties producerProperties() {
        final var properties = clientProperties();
        properties.setProperty(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.setProperty(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.setProperty(ProducerConfig.CLIENT_ID_CONFIG, "test-bootable-producer-" + _nodeId);
        return properties;
    }

    /**
     * {@link #clientProperties()} plus the group, the String deserializers and {@code earliest} of {@link #consumer}.
     */
    public Properties consumerProperties(final String groupId) {
        final var properties = clientProperties();
        properties.setProperty(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        properties.setProperty(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.setProperty(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.setProperty(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.setProperty(ConsumerConfig.CLIENT_ID_CONFIG, "test-bootable-consumer-" + groupId);
        return properties;
    }

    /**
     * A producer talking to the running broker, as any client of the deployment gets it. The caller closes it.
     */
    public KafkaProducer<String, String> producer() {
        return new KafkaProducer<>(producerProperties());
    }

    /**
     * A consumer of {@code groupId}, subscribed to {@code topics}, reading from the beginning of them. The caller
     * closes it.
     */
    public KafkaConsumer<String, String> consumer(final String groupId, final String... topics) {
        final var consumer = new KafkaConsumer<String, String>(consumerProperties(groupId));
        consumer.subscribe(List.of(topics));
        return consumer;
    }

    /**
     * An {@link Admin} client of the running broker: {@code listTopics()}, {@code createTopics()},
     * {@code describeTopics()}, {@code listConsumerGroupOffsets()} - the assertions a producer and a consumer cannot
     * do. The caller closes it.
     */
    public Admin admin() {
        return Admin.create(clientProperties());
    }

    /** The running broker, for the assertions a client cannot do; see {@link BrokerServer}. */
    public BrokerServer broker() {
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
     * The port of the client listener - with {@link #DEFAULT_PORT} configured, the free port the operating system
     * picked, which is why a test reads its endpoint here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /** The port of the controller listener, allocated by the extension when the configuration names none. */
    public int getControllerPort() {
        return _controllerPort;
    }

    /** The address both listeners are bound to. */
    public InetAddress getListenAddress() {
        return _listenAddress;
    }

    /** The directory of the log directories, absolute. */
    public Path getBaseDir() {
        return _baseDir;
    }

    /** The directory holding the KRaft metadata, inside {@link #getBaseDir()}. */
    public Path getMetadataDir() {
        return _baseDir == null ? null : _baseDir.resolve(METADATA_DIRECTORY);
    }

    /** The directory holding the partition logs, inside {@link #getBaseDir()}. */
    public Path getLogsDir() {
        return _baseDir == null ? null : _baseDir.resolve(LOGS_DIRECTORY);
    }

    /**
     * The cluster id in effect: the configured one when this extension formatted the storage, the id stored in
     * {@code meta.properties} when the node joined a storage directory that was formatted before.
     */
    public String getClusterId() {
        return _clusterId;
    }

    /** The node id of the running node, which is its broker id as well. */
    public int getNodeId() {
        return _nodeId;
    }

    /** The topic names of {@link #TOPICS_PROPERTY}, in configuration order. */
    public List<String> getTopics() {
        return _topics;
    }

    private BrokerServer requireBroker() {
        final var broker = _broker;
        if (broker == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no Kafka broker running; start() it before using it");
        }
        return broker;
    }

    /**
     * The broker settings of the node: the ones of a single combined KRaft node on {@link #DEFAULT_ADDRESS}, the keys
     * of the configuration that name them, and the free-form settings of {@link #BROKER_CONFIG_PROPERTY} and
     * {@link #CONFIG_FILE_PROPERTY} on top of them - so a test can set any broker setting without the extension having
     * to know it.
     */
    private Properties brokerProperties(final Properties properties, final int port, final int controllerPort,
            final Path metadataDir, final Path logsDir) {
        final var settings = new Properties();
        settings.setProperty("process.roles", "broker,controller");
        settings.setProperty("node.id", Integer.toString(_nodeId));
        settings.setProperty("broker.id", Integer.toString(_nodeId));
        settings.setProperty("listeners", LISTENER_NAME + "://" + _listenAddress.getHostAddress() + ':' + port + ','
                + CONTROLLER_LISTENER_NAME + "://" + _listenAddress.getHostAddress() + ':' + controllerPort);
        // The advertised endpoint of the client listener, with port 0 in it: the broker replaces that with the port it
        // bound, so the metadata clients get names the endpoint they can reach.
        settings.setProperty("advertised.listeners",
                LISTENER_NAME + "://" + _listenAddress.getHostAddress() + ':' + port);
        settings.setProperty("listener.security.protocol.map",
                LISTENER_NAME + ":PLAINTEXT," + CONTROLLER_LISTENER_NAME + ":PLAINTEXT");
        settings.setProperty("controller.listener.names", CONTROLLER_LISTENER_NAME);
        settings.setProperty("inter.broker.listener.name", LISTENER_NAME);
        // The voter of the Raft quorum of one: `{id}@{host}:{port}`, the form QuorumConfig.parseVoterConnections
        // demands of every entry. The node id and the port are concatenated as strings - int + char is arithmetic, and
        // Kafka then reports the entry as unparseable.
        settings.setProperty("controller.quorum.voters",
                Integer.toString(_nodeId) + "@" + _listenAddress.getHostAddress() + ":" + controllerPort);
        settings.setProperty("log.dirs", logsDir.toString());
        settings.setProperty("metadata.log.dir", metadataDir.toString());
        // The replication of the internal topics of a one-node cluster: Kafka refuses to come up when they ask for
        // more replicas than there are brokers.
        settings.setProperty("offsets.topic.replication.factor", "1");
        settings.setProperty("transaction.state.log.replication.factor", "1");
        settings.setProperty("transaction.state.log.min.isr", "1");
        // A consumer group that gets its first member rebalances at once, instead of waiting for a member that a
        // single-node test will not add.
        settings.setProperty("group.initial.rebalance.delay.ms", "0");
        settings.setProperty("auto.create.topics.enable", Boolean.toString(Boolean.parseBoolean(
                properties.getProperty(AUTO_CREATE_PROPERTY, Boolean.toString(DEFAULT_AUTO_CREATE_TOPICS)))));
        // The settings of the configuration that are broker settings: key=value pairs, and a file, in that order.
        // An empty segment, the empty property splits into, carries no '=' and is skipped below.
        for (final var pair : properties.getProperty(BROKER_CONFIG_PROPERTY, "").split(";")) {
            final var equals = pair.indexOf('=');
            if (equals > 0) {
                settings.setProperty(pair.substring(0, equals).trim(), pair.substring(equals + 1).trim());
            }
        }
        final var file = properties.getProperty(CONFIG_FILE_PROPERTY);
        if (file != null && !file.isBlank()) {
            try (final var reader = Files.newBufferedReader(Path.of(file), StandardCharsets.UTF_8)) {
                final var fromFile = new Properties();
                fromFile.load(reader);
                settings.putAll(fromFile);
            } catch (IOException | RuntimeException ex) {
                throw new IllegalStateException("cannot read " + CONFIG_FILE_PROPERTY + '=' + file, ex);
            }
        }
        return settings;
    }

    /**
     * Formats the log directories of the node with the {@link Formatter} of Kafka, unless they carry
     * {@value #META_PROPERTIES_FILE} already.
     *
     * @return {@code true} when the directories were formatted by this call, {@code false} when the node joined them
     */
    private boolean format(final Path metadataDir, final Path logsDir, final int nodeId, final String clusterId)
            throws Exception {
        if (Files.isRegularFile(metadataDir.resolve(META_PROPERTIES_FILE))) {
            return false;
        }
        // Kafka's own formatter, the one behind kafka-storage.sh: it writes meta.properties into every directory,
        // with a directory id, and the bootstrap checkpoint of the cluster into the metadata directory.
        final var formatter = new Formatter().setPrintStream(logPrintStream()).setNodeId(nodeId).setClusterId(clusterId)
                .setReleaseVersion(MetadataVersion.latestProduction())
                .setControllerListenerName(CONTROLLER_LISTENER_NAME)
                .setDirectories(List.of(logsDir.toString(), metadataDir.toString()))
                .setMetadataLogDirectory(metadataDir.toString());
        formatter.run();
        return true;
    }

    /**
     * Creates the topics of {@link #TOPICS_PROPERTY} - one partition, one replica, the only shape a one-node cluster
     * can serve - and waits until every partition of them has a leader, so the first test of a deployment can produce
     * to its topic on its first line.
     *
     * @return the number of partitions of the topics of the configuration
     */
    private int createTopics(final List<String> topics) throws Exception {
        if (topics.isEmpty()) {
            return 0;
        }
        var partitions = 0;
        try (final var admin = admin()) {
            final var existing = admin.listTopics().names().get(TOPIC_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            final var missing = topics.stream().filter(topic -> !existing.contains(topic))
                    .map(topic -> new NewTopic(topic, 1, (short) 1)).toList();
            if (!missing.isEmpty()) {
                admin.createTopics(missing).all().get(TOPIC_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
            final var deadline = System.currentTimeMillis() + TOPIC_READY_TIMEOUT_MS;
            final var pending = new LinkedHashSet<>(topics);
            while (!pending.isEmpty()) {
                final var descriptions = admin.describeTopics(new ArrayList<>(pending)).allTopicNames()
                        .get(TOPIC_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                final var waiting = new ArrayList<String>();
                pending.clear();
                for (final var entry : descriptions.entrySet()) {
                    final var leaderless = entry.getValue().partitions().stream()
                            .anyMatch(partition -> partition.leader() == null);
                    if (leaderless) {
                        pending.add(entry.getKey());
                        waiting.add(entry.getKey());
                    } else {
                        partitions += entry.getValue().partitions().size();
                    }
                }
                if (pending.isEmpty()) {
                    break;
                }
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException(
                            "no leader for " + waiting + " within " + TOPIC_READY_TIMEOUT_MS + " ms of creating them");
                }
                Thread.sleep(TOPIC_READY_POLL_MS);
            }
        }
        return partitions;
    }

    /**
     * Shuts the node down, swallowing what a part of it reports: a broker that cannot finish its controlled shutdown
     * must not keep the controller, and with it the JVM, alive.
     */
    private static void shutdown(final BrokerServer broker, final ControllerServer controller, final Metrics metrics,
            final int nodeId) {
        if (broker != null) {
            try {
                broker.shutdown();
            } catch (RuntimeException | Error ex) {
                _LOGGER.log(Level.WARNING, STOP_MARKER + " the broker shutdown reported " + ex, ex);
            }
        }
        if (controller != null) {
            try {
                controller.shutdown();
            } catch (RuntimeException | Error ex) {
                _LOGGER.log(Level.WARNING, STOP_MARKER + " the controller shutdown reported " + ex, ex);
            }
        }
        try {
            AppInfoParser.unregisterAppInfo(Server.MetricsPrefix(), Integer.toString(nodeId), metrics);
        } catch (RuntimeException | Error ex) {
            _LOGGER.log(Level.FINE, STOP_MARKER + " unregistering the app info of the broker reported " + ex, ex);
        }
        if (metrics != null) {
            // Neither BrokerServer nor ControllerServer closes the metrics registry it was handed, and the JMX
            // reporter of a combined node registers names under its node id: closing it is what lets the next
            // start() of a test JVM register them again.
            try {
                metrics.close();
            } catch (RuntimeException | Error ex) {
                _LOGGER.log(Level.WARNING, STOP_MARKER + " closing the broker metrics reported " + ex, ex);
            }
        }
    }

    /** A free port on {@code address}, bound once and released again; see the class javadoc on the ports. */
    private static int freePort(final InetAddress address) throws IOException {
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress(address, 0));
            return socket.getLocalPort();
        }
    }

    /** The lines the Kafka formatter prints, sent into the log of this JVM instead of standard output. */
    private static PrintStream logPrintStream() {
        return new PrintStream(new OutputStream() {

            private final StringBuilder _line = new StringBuilder();

            @Override
            public void write(final int byteValue) {
                if (byteValue == '\n') {
                    flush();
                } else {
                    _line.append((char) byteValue);
                }
            }

            @Override
            public void write(final byte[] bytes, final int offset, final int length) {
                for (var i = 0; i < length; i++) {
                    write(bytes[offset + i]);
                }
            }

            @Override
            public void flush() {
                if (_line.length() > 0) {
                    _LOGGER.info(_line.toString());
                    _line.setLength(0);
                }
            }
        }, true);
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
