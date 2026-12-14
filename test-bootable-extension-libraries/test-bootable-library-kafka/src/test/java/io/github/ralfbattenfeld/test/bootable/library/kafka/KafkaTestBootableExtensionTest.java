package io.github.ralfbattenfeld.test.bootable.library.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Asserts what {@link KafkaTestBootableExtension} does with its two lifecycle calls, in this JVM: the broker is a
 * library broker, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One extension
 * instance is shared by the methods, in the order below, because they assert on a sequence: the start that formats the
 * storage, binds the listener and creates the fixture topics, a produce and a consume over that listener, the repeated
 * start that must not disturb the running node, the stop that closes the port, a new start that has to find the topics
 * and the records of the previous run in the storage directory - and the markers the calls left in the marker file, the
 * same channel the ITs of the CDI module read.
 * <p>
 * Two settings keep the test alone on the machine: {@link KafkaTestBootableExtension#PORT_PROPERTY} is
 * {@value KafkaTestBootableExtension#DEFAULT_PORT}, so the operating system picks a free client port (and the extension
 * allocates a free controller port), and the storage of the node lives under {@value #BASE_DIR}, the target directory
 * of this module, which is emptied before the first start - the test asserts on a cluster it created itself.
 * <p>
 * The cost of this test is the broker: {@code mvn test} on this module starts a real Kafka node, a second per test
 * method sequence, which is why the class asserts a lot per start.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("KafkaTestBootableExtension starts a real Kafka broker and shuts it down again")
class KafkaTestBootableExtensionTest {

    private static final KafkaTestBootableExtension EXTENSION = new KafkaTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "kafka-library-markers.txt");

    /** Directory of the log directories of this test, relative to the module base directory. */
    private static final Path BASE_DIR = Path.of("target", "kafka-unit");

    /** The fixture topics of {@link KafkaTestBootableExtension#TOPICS_PROPERTY}, with a space, to prove the trim. */
    private static final String TOPICS = "orders, shipments";

    private static final String TOPIC = "orders";

    private static final String TOPIC_OTHER = "shipments";

    /** The records this test produces over the endpoint of the extension. */
    private static final List<String> MESSAGES = List.of("first order", "second order", "third order");

    /** How long a client of the broker may take; a local broker answers in milliseconds. */
    private static final int TIMEOUT_SECONDS = 30;

    @BeforeAll
    static void startClean() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer of the marker file, and the storage
        // directory is this test's own - a cluster of an earlier run in it would change the cluster id and the topics.
        Files.deleteIfExists(MARKER_FILE);
        deleteTree(BASE_DIR);
    }

    @Test
    @Order(1)
    @DisplayName("start() formats the storage, binds the listeners and creates the fixture topics")
    void startBringsUpTheNode() throws Exception {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the broker reports no client port: " + EXTENSION.url() + " configured "
                        + KafkaTestBootableExtension.PORT_PROPERTY + '=' + KafkaTestBootableExtension.DEFAULT_PORT);
        assertTrue(EXTENSION.getControllerPort() > 0,
                () -> "the node reports no controller port: " + EXTENSION.controllerUrl());
        assertEquals(BASE_DIR.toAbsolutePath(), EXTENSION.getBaseDir(), "the base directory of the configuration");
        assertTrue(
                Files.isRegularFile(
                        EXTENSION.getMetadataDir().resolve(KafkaTestBootableExtension.META_PROPERTIES_FILE)),
                () -> "the metadata directory of the node carries no meta.properties: " + EXTENSION.getMetadataDir());
        assertTrue(Files.isDirectory(EXTENSION.getLogsDir()),
                () -> "the node has no log directory: " + EXTENSION.getLogsDir());
        assertEquals(List.of(TOPIC, TOPIC_OTHER), EXTENSION.getTopics(), "the fixture topics of the configuration");
        assertEquals(KafkaTestBootableExtension.DEFAULT_NODE_ID, EXTENSION.getNodeId(),
                "the node id of the single node");
        // In combined mode the node id of the node is its broker id as well, which is what its controller registers.
        assertEquals(EXTENSION.getNodeId(), EXTENSION.broker().config().nodeId(), "the node id of the running broker");
        assertEquals(EXTENSION.getNodeId(), EXTENSION.broker().config().brokerId(),
                "the broker id of the running broker");
        assertEquals(EXTENSION.getListenAddress().getHostAddress() + ':' + EXTENSION.getListenPort(),
                EXTENSION.bootstrapServers(), "the endpoint a client of the extension is told to use");
        // A cluster id is the base64 of a UUID: 22 characters, the length the formatter of Kafka writes into
        // meta.properties and the extension reports for the node that joined it.
        assertEquals(22, EXTENSION.getClusterId().length(), "the cluster id in effect: " + EXTENSION.getClusterId());
    }

    @Test
    @Order(2)
    @DisplayName("an Admin client over the endpoint sees one node, the fixture topics and their leaders")
    void adminSeesTheCluster() throws Exception {
        try (final var admin = EXTENSION.admin()) {
            final var nodes = admin.describeCluster().nodes().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(1, nodes.size(), "the cluster the client sees is not the one node of the extension: " + nodes);
            final var node = nodes.iterator().next();
            assertTrue(node.id() == EXTENSION.getNodeId(),
                    () -> "the node of the cluster is not the node of the extension: " + node);
            final var names = admin.listTopics().names().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(names.containsAll(List.of(TOPIC, TOPIC_OTHER)),
                    () -> "the fixture topics of start() are not in the cluster: " + names);
            for (final var topic : List.of(TOPIC, TOPIC_OTHER)) {
                final var partitions = admin.describeTopics(List.of(topic)).allTopicNames()
                        .get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get(topic).partitions();
                assertEquals(1, partitions.size(), "the fixture topic " + topic + " is not a single-partition topic");
                assertNotNull(partitions.get(0).leader(), "the fixture topic " + topic + " has no leader");
                assertTrue(EXTENSION.getTopics().contains(topic),
                        "the leader check ran on a topic of the configuration");
            }
        }
    }

    @Test
    @Order(3)
    @DisplayName("a producer and a consumer of the extension talk to the broker over its endpoint")
    void produceAndConsume() throws Exception {
        try (final var producer = EXTENSION.producer()) {
            for (final var message : MESSAGES) {
                final var metadata = producer.send(new ProducerRecord<>(TOPIC, "customer", message))
                        .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                assertEquals(0, metadata.partition(), "the single-partition topic got another partition");
                assertTrue(metadata.offset() >= 0, "the broker acknowledged no offset: " + metadata);
            }
        }
        assertEquals(MESSAGES, consume("unit-test-group", TOPIC, MESSAGES.size()),
                "the records of the producer, read back from the topic");
        // The consumer of a topic that is there and empty: the round trip must not leak into another topic.
        assertTrue(consume("unit-test-group-other", TOPIC_OTHER, 0).isEmpty(),
                "records arrived on the topic nothing produced to");
    }

    @Test
    @Order(4)
    @DisplayName("a second start() keeps the single node and its data")
    void repeatedStartKeepsTheNode() throws Exception {
        final var port = EXTENSION.getListenPort();
        final var controllerPort = EXTENSION.getControllerPort();
        final var clusterId = EXTENSION.getClusterId();
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "start() did not count the repeated call");
        assertEquals(port, EXTENSION.getListenPort(), "the repeated start() moved the listener off port " + port);
        assertEquals(controllerPort, EXTENSION.getControllerPort(),
                "the repeated start() moved the controller off port " + controllerPort);
        assertEquals(clusterId, EXTENSION.getClusterId(), "the repeated start() replaced the cluster");
        assertEquals(MESSAGES, consume("unit-test-group-again", TOPIC, MESSAGES.size()),
                "the repeated start() reset the content of the topic");
    }

    @Test
    @Order(5)
    @DisplayName("stop() closes the endpoint and leaves the storage behind")
    void stopClosesTheEndpoint() throws Exception {
        final var port = EXTENSION.getListenPort();
        final var endpoint = EXTENSION.bootstrapServers();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertThrows(IllegalStateException.class, EXTENSION::producer,
                "the extension hands out a producer after stop()");
        assertThrows(IllegalStateException.class, EXTENSION::admin,
                "the extension hands out an Admin client after stop()");
        assertThrows(ConnectException.class, () -> {
            try (final var socket = new Socket()) {
                socket.connect(new InetSocketAddress(EXTENSION.getListenAddress(), port), 2_000);
            }
        }, () -> "a broker is still answering on " + endpoint);
        assertTrue(
                Files.isRegularFile(
                        EXTENSION.getMetadataDir().resolve(KafkaTestBootableExtension.META_PROPERTIES_FILE)),
                () -> "the metadata of the cluster is gone with the shutdown: " + EXTENSION.getMetadataDir());
        try (final var logs = Files.list(EXTENSION.getLogsDir())) {
            assertTrue(logs.anyMatch(log -> {
                final var fileName = log.getFileName();
                return fileName != null && fileName.toString().startsWith(TOPIC + '-');
            }), () -> "no partition directory of the produced records in " + EXTENSION.getLogsDir());
        }
        EXTENSION.stop();
    }

    @Test
    @Order(6)
    @DisplayName("the storage of the shut down node joins a new node, with its topics and its records")
    void storageSurvivesTheShutdown() throws Exception {
        // The configuration of a next deployment on the directory the previous one left behind: no fixture topics,
        // because the topics of the previous run are already in the storage - and no cluster id, which is the point of
        // the assertion below: the node joins the cluster of the directory instead of becoming a new one.
        final var properties = configuration();
        properties.remove(KafkaTestBootableExtension.TOPICS_PROPERTY);
        final var clusterId = EXTENSION.getClusterId();
        EXTENSION.start(properties);
        assertTrue(EXTENSION.isStarted(), "start() on the storage of the previous run did not start");
        assertEquals(clusterId, EXTENSION.getClusterId(),
                "the new node did not join the cluster of the storage directory it found");
        try (final var admin = EXTENSION.admin()) {
            final var names = admin.listTopics().names().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(names.containsAll(List.of(TOPIC, TOPIC_OTHER)),
                    () -> "the topics of the previous run are not in the joined cluster: " + names);
        }
        // A fresh group: the group of the previous run committed its offsets and would resume behind the records of the
        // run that is over, which would say nothing about the records on disk.
        assertEquals(MESSAGES, consume("after-restart", TOPIC, MESSAGES.size()),
                "the records of the previous run, in a topic of the joined cluster");
        EXTENSION.stop();
    }

    @Test
    @Order(7)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        final var name = KafkaTestBootableExtension.class.getName();
        EXTENSION.stop();
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        assertTrue(markers.contains(KafkaTestBootableExtension.START_MARKER + ' ' + name + " startCount=1"),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("bootstrapServers=" + EXTENSION.getListenAddress().getHostAddress() + ':'),
                () -> "the start marker does not report the endpoint of the broker: " + markers);
        assertTrue(markers.contains("storageFormatted=true"),
                () -> "the first start() does not report formatting the storage: " + markers);
        assertTrue(markers.contains("topics=[" + TOPIC + ", " + TOPIC_OTHER + "] partitions=2"),
                () -> "the start marker does not report the created fixture topics: " + markers);
        assertTrue(
                markers.contains(KafkaTestBootableExtension.START_MARKER + ' ' + name + " startCount=2") && markers
                        .contains("already running on " + EXTENSION.getListenAddress().getHostAddress() + ':'),
                () -> "the repeated start() is not reported as a no-op: " + markers);
        assertTrue(markers.contains(KafkaTestBootableExtension.STOP_MARKER + ' ' + name + " bootstrapServers="),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("startCount=3") && markers.contains("storageFormatted=false"),
                () -> "the restart on the existing storage does not report that it joined it: " + markers);
        assertTrue(
                markers.contains(KafkaTestBootableExtension.STOP_MARKER + ' ' + name + " no Kafka broker was running"),
                () -> "the stop() of a stopped extension is not reported: " + markers);
    }

    @AfterAll
    static void ensureBrokerIsShutDown() {
        // Idempotent: a second stop() only reports that no broker was running.
        EXTENSION.stop();
    }

    /**
     * Reads {@code expected} records of {@code topic} from the beginning of it, as a client of the deployment would:
     * the first poll of a new group needs a rebalance, so this polls until the records are there and the deadline of
     * the broker is over.
     */
    private static List<String> consume(final String groupId, final String topic, final int expected) {
        final var values = new ArrayList<String>();
        try (final var consumer = EXTENSION.consumer(groupId, topic)) {
            final var deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
            while (values.size() < expected && System.currentTimeMillis() < deadline) {
                for (final var record : consumer.poll(Duration.ofSeconds(2))) {
                    values.add(record.value());
                }
            }
        }
        return values;
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: free ports, the directory of
     * the log directories, the fixture topics and the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(KafkaTestBootableExtension.PORT_PROPERTY,
                String.valueOf(KafkaTestBootableExtension.DEFAULT_PORT));
        properties.setProperty(KafkaTestBootableExtension.BASE_DIR_PROPERTY, BASE_DIR.toString());
        properties.setProperty(KafkaTestBootableExtension.TOPICS_PROPERTY, TOPICS);
        properties.setProperty(KafkaTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }

    private static void deleteTree(final Path directory) throws Exception {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            for (final var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
