package io.github.ralfbattenfeld.test.bootable.library.kafkatoxiproxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import io.github.ralfbattenfeld.test.bootable.library.kafka.KafkaTestBootableExtension;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jboss.weld.junit.jupiter.WeldInitiator;
import org.jboss.weld.junit.jupiter.WeldJunit5Extension;
import org.jboss.weld.junit.jupiter.WeldSetup;

/**
 * The Weld twin of {@link CdiExtensionKafkaToxiproxyIT}: the same Kafka chaos library and the same
 * {@link TestBootableCdiExtension} portable extension, but in a Weld SE container instead of a TomEE OpenEJB one.
 * {@link WeldJunit5Extension} boots the Weld container in the test JVM - once for the whole class,
 * {@link TestInstance.Lifecycle#PER_CLASS} - from {@link #weld}, which registers {@link TestBootableCdiExtension} as
 * the container's portable extension (the Weld counterpart of the composer's {@code @CdiExtensions}) and the Kafka and
 * chaos extensions as the beans of the container. The explicit registration is not optional: the {@link WeldInitiator}
 * of {@link WeldJunit5Extension} disables automatic discovery, and with it the service-loader pickup of portable
 * extensions.
 * <p>
 * Nothing in this test calls {@code start()} either: the CDI extension observes {@code AfterDeploymentValidation},
 * discovers both {@code ITestBootableExtension} beans - the Kafka extension first, its bean identifier sorts before the
 * chaos one - and starts them in that order, so by the first test line of this class the container has a broker and a
 * ToxiProxy in front of it. The test then injects both beans and runs real produce and consume transactions over the
 * endpoint the chaos extension reports - the listen endpoint of the proxy - and cuts that endpoint on purpose, the
 * chaos the library exists for.
 * <p>
 * The data plane only flows through the proxy when the broker advertises its endpoint, so the container configures the
 * broker with {@code advertised.listeners} on the fixed listen port of the proxy and the clients of this test use
 * {@link KafkaToxiproxyTestBootableExtension#bootstrapServers()} - the pairing the class javadoc of the chaos extension
 * describes. The container starts no fixture topics: the Kafka extension starts before the proxy exists, and the admin
 * client it creates its fixture topics with would follow the advertised endpoint to a port nothing listens on yet - so
 * the topic of this run is created through the proxy by the test itself, a transaction over the chaotic path like every
 * other one below.
 * <p>
 * The IT needs a ToxiProxy server and skips itself when none is available: a server answering on {@code
 * toxiproxy.host:toxiproxy.port} (the defaults, {@code 127.0.0.1:8474}), or a {@code toxiproxy-server} binary named by
 * {@code -Dtoxiproxy.executable=<path>}, which the chaos extension starts and stops itself. Run it with {@code
 * mvn verify} (it is an IT, the container boot, the broker and the proxy cost a few seconds).
 * <p>
 * The marker file of the run carries the lines of the chaos extension only: both extensions truncate it on their first
 * write - the pattern of every library of this project - and the chaos extension is the last to start, so its STARTED
 * marker is what remains of the first writes. The lifecycle of the broker is asserted on its bean instead.
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisabledIf("toxiProxyServerUnavailable")
class WeldCdiExtensionKafkaToxiproxyIT {

    /** The Weld container of the class: the CDI portable extension, the Kafka and the chaos extensions as its beans. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, KafkaTestBootableExtension.class,
            KafkaToxiproxyTestBootableExtension.class).build();

    /**
     * The directory of the log directories of this run, inside the target directory of the module; its own directory,
     * so the run does not share storage with the openejb-junit twin of this module.
     */
    private static final Path BASE_DIR = Path.of("target", "kafka-toxiproxy-weld-cdi-it");

    /** The marker file of this run; see {@link KafkaToxiproxyTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-kafka-toxiproxy-markers.txt");

    /** The topic of this run, created through the proxy by {@link #theTopicOfTheRunIsCreatedThroughTheProxy()}. */
    private static final String TOPIC = "chaos";

    /**
     * The port the proxy of the container listens on, and the port the broker of the container advertises: fixed for
     * the run, so the two know each other's endpoint before the first byte of the container flows. Picked free at the
     * class initialisation below.
     */
    private static final int PROXY_LISTEN_PORT = freePort();

    /**
     * The broker port of this run: not the port of the openejb-junit twin of this module, so the two runs cannot
     * collide on the port even though they run in the same JVM.
     */
    private static final int BROKER_PORT = 19092;

    /** The records this test produces over the endpoint of the proxy. */
    private static final List<String> MESSAGES = List.of("chaos one", "chaos two", "chaos three");

    /** How long a client of the container may take; a local broker answers in milliseconds. */
    private static final int TIMEOUT_SECONDS = 30;

    /** How long the cut endpoint of {@link #chaosCutsTheTrafficAndRestoresIt()} may take to fail a send. */
    private static final int MAX_BLOCK_MILLIS = 3_000;

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the static initializer of the test class - and the storage
        // directory and the marker file of this run are deleted here for the same reason: the container creates them as
        // part of its boot.
        System.setProperty("test.bootable." + KafkaTestBootableExtension.PORT_PROPERTY, Integer.toString(BROKER_PORT));
        System.setProperty("test.bootable." + KafkaTestBootableExtension.BASE_DIR_PROPERTY, BASE_DIR.toString());
        // No kafka.topics: see the class javadoc - the fixture topics of the Kafka extension would follow the
        // advertised endpoint before the proxy listens on it. The topic of this run is created through the proxy.
        // The broker of the container advertises the endpoint of the proxy, so every connection of a client of the
        // proxy - the metadata fetch and the record traffic alike - goes through the proxy and sees its toxics.
        System.setProperty("test.bootable." + KafkaTestBootableExtension.BROKER_CONFIG_PROPERTY,
                "advertised.listeners=PLAINTEXT://127.0.0.1:" + PROXY_LISTEN_PORT);
        System.setProperty(KafkaToxiproxyTestBootableExtension.LISTEN_PORT_PROPERTY,
                Integer.toString(PROXY_LISTEN_PORT));
        System.setProperty(KafkaToxiproxyTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        deleteTree(BASE_DIR);
        delete(MARKER_FILE);
    }

    /**
     * The bean of the Kafka extension of the container: the broker the proxy of this container sits in front of,
     * injected the way a test in a deployment obtains it.
     */
    @Inject
    KafkaTestBootableExtension kafka;

    /** The bean of the chaos extension of the container: the proxy, its client and its endpoints. */
    @Inject
    KafkaToxiproxyTestBootableExtension chaos;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheBrokerAndTheProxyInFrontOfIt() throws Exception {
        assertNotNull(kafka, "the container has no KafkaTestBootableExtension bean to inject");
        assertNotNull(chaos, "the container has no KafkaToxiproxyTestBootableExtension bean to inject");
        assertTrue(kafka.isStarted(), "the CDI extension did not start the Kafka extension of the container");
        assertTrue(chaos.isStarted(), "the CDI extension did not start the chaos extension of the container");
        assertEquals(1, kafka.getStartCount(), "the container started the Kafka extension more than once");
        assertEquals(1, chaos.getStartCount(), "the container started the chaos extension more than once");
        // The upstream of the proxy is the endpoint of the broker: the chaos extension resolved it from the bean of
        // the container, the way it does in every deployment.
        assertEquals(kafka.bootstrapServers(), chaos.upstream(), () -> "the proxy of the container forwards to "
                + chaos.upstream() + " instead of the broker at " + kafka.bootstrapServers());
        assertEquals("127.0.0.1:" + PROXY_LISTEN_PORT, chaos.bootstrapServers(),
                "the endpoint a chaotic client of the container is told to use");
        assertNotNull(chaos.client().version(), "the client of the proxy cannot reach the ToxiProxy server");
        assertTrue(chaos.proxy().isEnabled(), "the proxy of the container starts disabled");
        // The markers of the chaos extension in the file the run configures: started, on the fixed port, and not
        // failed - the broker of the run is the proof that the proxy has an upstream worth forwarding to.
        final var markers = Files.readString(MARKER_FILE);
        assertTrue(markers.contains(KafkaToxiproxyTestBootableExtension.START_MARKER),
                "no STARTED marker of the chaos extension: " + markers);
        assertTrue(markers.contains("proxyCreated=true"),
                "the proxy of the container was not created by the extension: " + markers);
        assertFalse(markers.contains("FAILED"), "the chaos extension reported a failure: " + markers);
    }

    @Test
    @Order(2)
    void theTopicOfTheRunIsCreatedThroughTheProxy() throws Exception {
        // The topic of the run, created by the admin client of the chaos extension: its bootstrap endpoint is the
        // listen endpoint of the proxy, so the creation itself is a transaction over the chaotic path - the proxy
        // forwards it to the broker, and the broker answers with the endpoint it advertises: the proxy again.
        try (final var admin = chaos.admin()) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            final var names = admin.listTopics().names().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue(names.contains(TOPIC), "the topic of the run is not in the cluster of the container: " + names);
        }
    }

    @Test
    @Order(3)
    void produceAndConsumeThroughTheProxy() throws Exception {
        try (final var producer = chaos.producer()) {
            for (final var message : MESSAGES) {
                final var metadata = producer.send(new ProducerRecord<>(TOPIC, "chaos", message)).get(TIMEOUT_SECONDS,
                        TimeUnit.SECONDS);
                assertEquals(0, metadata.partition(),
                        "the single-partition topic of the container took another partition");
            }
        }
        final var consumed = new ArrayList<String>();
        try (final var consumer = chaos.consumer("weld-chaos-it-group", TOPIC)) {
            final var deadline = System.currentTimeMillis() + TIMEOUT_SECONDS * 1_000L;
            while (consumed.size() < MESSAGES.size() && System.currentTimeMillis() < deadline) {
                final ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (final ConsumerRecord<String, String> record : records) {
                    consumed.add(record.value());
                }
            }
        }
        assertEquals(MESSAGES, consumed, "the records of the container, read back over the endpoint of its proxy");
    }

    @Test
    @Order(4)
    void chaosCutsTheTrafficAndRestoresIt() throws Exception {
        // A producer of the container that gives up quickly when the endpoint it is told about does not answer:
        // the metadata refresh of a blocked send is what fails first when the proxy is cut.
        final var properties = chaos.producerProperties();
        properties.setProperty(ProducerConfig.MAX_BLOCK_MS_CONFIG, Integer.toString(MAX_BLOCK_MILLIS));
        try (final var producer = new KafkaProducer<String, String>(properties)) {
            // The cut: the proxy of the container is disabled, every connection to its endpoint is refused, and a
            // send of the producer cannot refresh its metadata.
            chaos.proxy().disable();
            assertThrows(ExecutionException.class,
                    () -> producer.send(new ProducerRecord<>(TOPIC, "chaos", "lost in the cut")).get(TIMEOUT_SECONDS,
                            TimeUnit.SECONDS),
                    "a send over the cut endpoint of the proxy succeeded: the proxy is not in the data plane");
            // The restoration: the proxy is enabled again, and the very next send of the same producer gets through -
            // the client recovers on its own, which is what a chaos test of a producer is for.
            chaos.proxy().enable();
            final var metadata = producer.send(new ProducerRecord<>(TOPIC, "chaos", "back after the cut"))
                    .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals(0, metadata.partition(), "the single-partition topic of the container took another partition");
        } finally {
            // The proxy of the container is the property of the container: the test puts it back the way it found
            // it, whatever the assertions above made of it.
            chaos.proxy().enable();
        }
    }

    /**
     * {@code true} when no ToxiProxy server is available for this run, and the class disables itself: a server
     * answering on the API address the chaos extension is configured with - the {@code toxiproxy.host:toxiproxy.port}
     * system properties of this JVM, the defaults of the extension - or a {@code toxiproxy-server} binary the extension
     * can start itself, named by the {@code toxiproxy.executable} system property, is availability. Without either, the
     * class skips itself instead of failing the build of a machine that has no ToxiProxy.
     */
    static boolean toxiProxyServerUnavailable() {
        return !toxiProxyServerAvailable();
    }

    private static boolean toxiProxyServerAvailable() {
        final var executable = System.getProperty(KafkaToxiproxyTestBootableExtension.EXECUTABLE_PROPERTY, "");
        if (!executable.isBlank()) {
            return Files.isRegularFile(Path.of(executable));
        }
        final var host = System.getProperty(KafkaToxiproxyTestBootableExtension.HOST_PROPERTY,
                KafkaToxiproxyTestBootableExtension.DEFAULT_HOST);
        final var port = Integer.getInteger(KafkaToxiproxyTestBootableExtension.PORT_PROPERTY,
                KafkaToxiproxyTestBootableExtension.DEFAULT_PORT);
        try (final var socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 500);
            return true;
        } catch (IOException ex) {
            return false;
        }
    }

    /** A port of the operating system that is free at this moment: the listen port of the proxy of this run. */
    private static int freePort() {
        try (final var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException("cannot pick a free port for the proxy of this run", ex);
        }
    }

    private static void delete(final Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete " + path, ex);
        }
    }

    private static void deleteTree(final Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try (final var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ex) {
                    throw new IllegalStateException("cannot delete " + path, ex);
                }
            });
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete the storage directory of this run: " + directory, ex);
        }
    }
}
