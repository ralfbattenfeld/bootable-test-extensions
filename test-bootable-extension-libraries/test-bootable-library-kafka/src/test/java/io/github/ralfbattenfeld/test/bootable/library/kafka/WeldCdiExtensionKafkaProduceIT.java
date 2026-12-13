package io.github.ralfbattenfeld.test.bootable.library.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.errors.ApiException;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

import org.jboss.weld.junit.jupiter.WeldInitiator;
import org.jboss.weld.junit.jupiter.WeldJunit5Extension;
import org.jboss.weld.junit.jupiter.WeldSetup;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The Weld twin of {@link CdiExtensionKafkaProduceIT}: the same Kafka library and the same
 * {@link TestBootableCdiExtension} portable extension, but in a Weld SE container instead of a TomEE OpenEJB one.
 * {@link WeldJunit5Extension} boots the Weld container in the test JVM - once for the whole class,
 * {@link TestInstance.Lifecycle#PER_CLASS} - from {@link #weld}, which registers {@link TestBootableCdiExtension} as
 * the container's portable extension (the Weld counterpart of the composer's {@code @CdiExtensions}) and
 * {@link KafkaTestBootableExtension} as the bean of the container. The explicit registration is not optional: the
 * {@link WeldInitiator} of {@link WeldJunit5Extension} disables automatic discovery, and with it the service-loader
 * pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link KafkaTestBootableExtension#start(Properties)} either: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the container and starts
 * them, so by the first test line of this class the container has already started the Kafka node - formatted its
 * storage, bound its listeners, elected its controller and created the fixture topics of
 * {@link KafkaTestBootableExtension#TOPICS_PROPERTY} - with the configuration this test passed as JVM system properties
 * in its static initializer, which is exactly where {@link TestBootableCdiExtension#configuration()} reads from. The
 * test then injects the bean of the container and runs real produce and consume transactions over the endpoint the
 * extension reports, exactly like the OpenEJB twin does.
 * <p>
 * The point of the class is the container: the openejb-junit IT proves the extension works in TomEE OpenEJB, this one
 * proves the very same pair works in Weld (weld-junit-jupiter 6, Weld SE), so the modules are not welded to a single
 * CDI implementation. Run it with {@code mvn verify} (it is an IT, the container boot and the broker cost a second).
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeldCdiExtensionKafkaProduceIT {

    /** The Weld container of the class: the CDI portable extension and the Kafka extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, KafkaTestBootableExtension.class).build();

    /**
     * The directory of the log directories of this run, inside the target directory of the module; its own directory,
     * so the run does not share storage with the openejb-junit twin of this module.
     */
    private static final Path BASE_DIR = Path.of("target", "kafka-weld-cdi-it");

    /** The marker file of this run; see {@link KafkaTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-kafka-markers.txt");

    /** The fixture topics of the container, with a space, to prove the trim of the extension. */
    private static final String TOPICS = "deployments, receipts";

    private static final String TOPIC = "deployments";

    private static final String TOPIC_OTHER = "receipts";

    /** A topic of the fixture of no kind: with auto-create off, writing to it must stay without a trace. */
    private static final String UNCREATED_TOPIC = "not-a-fixture-topic";

    /**
     * A node id of the container that is not the default of the extension, to prove the configuration arrived.
     */
    private static final int NODE_ID = 7;

    /**
     * The broker port of this run: the port of the openejb-junit twin of this module, so the two runs cannot collide on
     * the port even though they run in the same JVM.
     */
    private static final int PORT = 19092;

    /** The cluster id the container formats its storage with; the id in effect is asserted on below. */
    private static final String CLUSTER_ID = Uuid.randomUuid().toString();

    /** The records this test produces over the endpoint of the container. */
    private static final List<String> MESSAGES = List.of("deployed", "scaled", "removed");

    /** How long a client of the broker of the container may take; a local broker answers in milliseconds. */
    private static final int TIMEOUT_SECONDS = 30;

    /** The probe value this test puts into the configuration of the container. */
    private static final String PROBE = "weld-cdi-kafka-it";

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and TestBootableCdiExtension reads the configuration of the extensions from the JVM system
        // properties at that point. So the configuration belongs into the static initializer of the test class, and
        // the storage directory and the marker file of this run are deleted here for the same reason: the container
        // creates them as part of its boot.
        System.setProperty("test.bootable." + KafkaTestBootableExtension.PORT_PROPERTY, Integer.toString(PORT));
        System.setProperty("test.bootable." + KafkaTestBootableExtension.BASE_DIR_PROPERTY, BASE_DIR.toString());
        System.setProperty("test.bootable." + KafkaTestBootableExtension.TOPICS_PROPERTY, TOPICS);
        System.setProperty("test.bootable." + KafkaTestBootableExtension.NODE_ID_PROPERTY, Integer.toString(NODE_ID));
        System.setProperty("test.bootable." + KafkaTestBootableExtension.CLUSTER_ID_PROPERTY, CLUSTER_ID);
        // The one broker setting this IT turns off: the container may only write to the topics of its fixture, which
        // the autoCreateOff... test below proves over a client.
        System.setProperty("test.bootable." + KafkaTestBootableExtension.AUTO_CREATE_PROPERTY, "false");
        System.setProperty(KafkaTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        delete(BASE_DIR);
        delete(MARKER_FILE);
    }

    /**
     * The bean of the Weld container, injected by the extension: the same object the CDI extension started, obtained
     * the way a test in a deployment obtains it - which is what makes the assertions below assertions about the Kafka
     * node of a container, not about a broker this test constructed.
     */
    @Inject
    KafkaTestBootableExtension kafka;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheKafkaExtension() {
        assertNotNull(kafka, "the container has no KafkaTestBootableExtension bean to inject");
        assertTrue(kafka.isStarted(), "the CDI extension did not start the Kafka extension of the container");
        assertEquals(1, kafka.getStartCount(), "the container started the Kafka extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(KafkaTestBootableExtension.class, kafka.getClass(),
                "the injected Kafka extension is not a container-managed bean: " + kafka.getClass().getName());
        assertTrue(kafka.getListenPort() > 0,
                () -> "the broker of the container listens on no port: " + kafka.bootstrapServers());
        assertTrue(kafka.getControllerPort() > 0,
                () -> "the node of the container has no controller port: " + kafka.controllerUrl());
        assertEquals(NODE_ID, kafka.getNodeId(), "the node id of the container configuration");
        assertEquals(NODE_ID, kafka.broker().config().nodeId(),
                "the running broker runs with the node id of the container");
        assertEquals(CLUSTER_ID, kafka.getClusterId(), "the cluster id of the container configuration");
        assertEquals(List.of(TOPIC, TOPIC_OTHER), kafka.getTopics(),
                "the fixture topics of the container configuration");
        assertEquals(BASE_DIR.toAbsolutePath(), kafka.getBaseDir(), "the storage directory of the container");
        assertFalse(kafka.broker().config().autoCreateTopicsEnable(),
                "the broker setting of the container did not reach the broker it started");
    }

    @Test
    @Order(2)
    void fixtureTopicsOfTheContainerHaveLeaders() throws Exception {
        try (final var admin = kafka.admin()) {
            final var nodes = admin.describeCluster().nodes().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(1, nodes.size(), "the cluster of the container is not its one node: " + nodes);
            final var node = nodes.iterator().next();
            assertTrue(node.id() == NODE_ID, () -> "the node of the cluster is not the node of the container: " + node);
            final var names = admin.listTopics().names().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(names.containsAll(List.of(TOPIC, TOPIC_OTHER)),
                    () -> "the fixture topics of the container are not in its cluster: " + names);
            for (final var topic : List.of(TOPIC, TOPIC_OTHER)) {
                final var partitions = admin.describeTopics(List.of(topic)).allTopicNames()
                        .get(TIMEOUT_SECONDS, TimeUnit.SECONDS).get(topic).partitions();
                assertEquals(1, partitions.size(), "the fixture topic " + topic + " is not a single-partition topic");
                assertNotNull(partitions.get(0).leader(),
                        "the fixture topic " + topic + " of the container has no leader");
                assertTrue(partitions.get(0).leader().id() == NODE_ID,
                        () -> "the leader of " + topic + " is not the node of the container: " + partitions.get(0));
                assertEquals(1, partitions.get(0).isr().size(), "the replica set of " + topic + " is not the one node");
            }
        }
    }

    @Test
    @Order(3)
    void containerCanProduceAndConsume() throws Exception {
        try (final var producer = kafka.producer()) {
            for (final var message : MESSAGES) {
                final var metadata = producer.send(new ProducerRecord<>(TOPIC, "container", message))
                        .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                assertEquals(0, metadata.partition(),
                        "the single-partition topic of the container took another partition");
            }
        }
        assertEquals(MESSAGES, consume("weld-it-group", TOPIC, MESSAGES.size()),
                "the records of the container, read back over the endpoint of its broker");
    }

    @Test
    @Order(4)
    void aSecondClientUsesTheEndpointOfTheContainer() throws Exception {
        // Clients that know nothing about the bean beyond its client properties: that is how the code under test
        // reaches
        // the broker of the test - a producer of the container built from kafka.producerProperties() and a consumer
        // built from kafka.consumerProperties(), exactly as a client of a bootable JAR builds them.
        try (final var producer = new KafkaProducer<String, String>(kafka.producerProperties())) {
            producer.send(new ProducerRecord<>(TOPIC_OTHER, "receipt", "written by a plain client"))
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        try (final var consumer = new KafkaConsumer<String, String>(kafka.consumerProperties("plain-client"))) {
            consumer.subscribe(List.of(TOPIC_OTHER));
            final var values = new ArrayList<String>();
            final var deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
            while (values.isEmpty() && System.currentTimeMillis() < deadline) {
                for (final var record : consumer.poll(Duration.ofSeconds(2))) {
                    values.add(record.value());
                }
            }
            assertEquals(List.of("written by a plain client"), values,
                    "a plain client of the endpoint of the container did not read its own record");
        }
    }

    @Test
    @Order(5)
    void autoCreateOffRefusesATopicTheContainerDidNotCreate() throws Exception {
        // The broker setting of the container, proved over a client. A producer of a topic the cluster does not know
        // gets no metadata for it, and with auto.create.topics.enable=false nothing creates the topic on the way
        // either: send() hands out a future, so the refusal is read from that future, and the Admin client of the
        // container is the witness that the cluster stayed as the fixture left it.
        final var properties = kafka.producerProperties();
        properties.setProperty("max.block.ms", "2000");
        // A producer of a record it will never get metadata for: the record has to give up, and delivery.timeout.ms may
        // not be below request.timeout.ms + linger.ms, so the request timeout goes down with it.
        properties.setProperty("request.timeout.ms", "1000");
        properties.setProperty("delivery.timeout.ms", "3000");
        try (final var producer = new KafkaProducer<String, String>(properties)) {
            final var future = producer.send(new ProducerRecord<>(UNCREATED_TOPIC, "nobody", "refused"));
            final var ex = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS),
                    () -> "a producer wrote to " + UNCREATED_TOPIC
                            + ", with auto.create.topics.enable=false of the container");
            final var cause = ex.getCause();
            assertTrue(cause instanceof ApiException,
                    () -> "the write did not fail with an error of the broker, but with: " + cause);
            assertTrue(String.valueOf(cause).contains(UNCREATED_TOPIC),
                    () -> "not the refusal of the topic of the container: " + cause);
        }
        try (final var admin = kafka.admin()) {
            final var names = admin.listTopics().names().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertFalse(names.contains(UNCREATED_TOPIC),
                    () -> "the broker of the container created a topic out of a produce, with auto-create off: "
                            + names);
            assertTrue(names.containsAll(List.of(TOPIC, TOPIC_OTHER)),
                    () -> "the refusal of the produce cost the fixture topics of the container: " + names);
        }
    }

    @Test
    @Order(6)
    void containerConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = KafkaTestBootableExtension.START_MARKER + " " + KafkaTestBootableExtension.class.getName();
        assertTrue(markers.contains(started + " startCount=1"),
                "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("clusterId=" + CLUSTER_ID),
                "the start marker has no cluster id of the container configuration: " + markers);
        assertTrue(markers.contains("nodeId=" + NODE_ID), "the start marker has no node id: " + markers);
        assertTrue(markers.contains("baseDir=" + BASE_DIR.toAbsolutePath()),
                "the start marker has no storage directory of the container: " + markers);
        assertTrue(markers.contains("storageFormatted=true"),
                "the start marker does not report that the container formatted its storage: " + markers);
        assertTrue(markers.contains("autoCreateTopics=false"),
                "the start marker does not report the broker setting of the container: " + markers);
        assertTrue(markers.contains("topics=[" + TOPIC + ", " + TOPIC_OTHER + "] partitions=2"),
                "the start marker does not report the created fixture topics: " + markers);
        assertTrue(markers.contains("bootstrapServers=" + kafka.bootstrapServers()),
                "the start marker has no endpoint of the running broker: " + markers);
        assertTrue(markers.contains("controllerUrl=CONTROLLER://127.0.0.1:" + kafka.getControllerPort()),
                "the start marker has no controller endpoint of the running node: " + markers);
    }

    /**
     * Reads {@code expected} records of {@code topic} from the beginning of it, as a client of the container would.
     */
    private List<String> consume(final String groupId, final String topic, final int expected) {
        final var values = new ArrayList<String>();
        try (final var consumer = kafka.consumer(groupId, topic)) {
            final var deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
            while (values.size() < expected && System.currentTimeMillis() < deadline) {
                for (final var record : consumer.poll(Duration.ofSeconds(2))) {
                    values.add(record.value());
                }
            }
        }
        return values;
    }

    private static void delete(final Path path) {
        try {
            if (!Files.isDirectory(path)) {
                Files.deleteIfExists(path);
                return;
            }
            try (var paths = Files.walk(path)) {
                for (final var each : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(each);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete " + path, ex);
        }
    }
}
