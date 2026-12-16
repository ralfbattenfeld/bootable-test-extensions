package io.github.ralfbattenfeld.test.bootable.library.artemis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import jakarta.jms.JMSException;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.apache.activemq.artemis.jms.client.ActiveMQConnectionFactory;
import org.apache.activemq.artemis.jms.client.ActiveMQTopic;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Asserts what {@link ArtemisTestBootableExtension} does with its two lifecycle calls, in this JVM: the broker is an
 * embedded one, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One extension
 * instance is shared by the methods, in the order below, because they assert on a sequence: the start that opens the
 * acceptor and binds the fixture addresses, a JMS round trip over the endpoint of the broker, the repeated start that
 * must not disturb either, the stop that closes the acceptor, a new start that has to come up empty because the broker
 * keeps nothing, and the markers the calls left in the marker file - the same channel the integration tests of the CDI
 * module read, for the same reason (the log of a stopped broker is gone with it).
 * <p>
 * Two settings keep the test alone on the machine: the port is {@value ArtemisTestBootableExtension#DEFAULT_PORT}, so
 * the broker picks a free one, and the broker is the non-persistent one of the extension - nothing of it outlives the
 * test, so no cleanup of a data directory is needed.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("ArtemisTestBootableExtension starts a real Artemis broker and shuts it down again")
class ArtemisTestBootableExtensionTest {

    private static final ArtemisTestBootableExtension EXTENSION = new ArtemisTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "artemis-library-markers.txt");

    /** The fixture queue of the configuration, with a space, to prove the trim of the extension. */
    private static final String QUEUE = "unit-queue";

    private static final String QUEUE_OTHER = "other-queue";

    private static final String TOPIC = "unit-topic";

    /** How long a client of the broker may wait for a message; an embedded broker answers in milliseconds. */
    private static final long RECEIVE_TIMEOUT_MILLIS = 10_000;

    @BeforeAll
    static void startClean() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer of the marker file, and the broker of
        // the extension is non-persistent, so no state of an earlier run can break the test.
        Files.deleteIfExists(MARKER_FILE);
    }

    @Test
    @Order(1)
    @DisplayName("start() opens the transport acceptor and reports the broker url")
    void startOpensEndpoint() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0, () -> "the broker does not report a port: " + EXTENSION.brokerUrl());
        assertTrue(EXTENSION.brokerUrl().equals("tcp://127.0.0.1:" + EXTENSION.getListenPort()),
                () -> "the broker url is not the acceptor endpoint of the extension: " + EXTENSION.brokerUrl());
        assertTrue(EXTENSION.broker().isStarted(), "the broker of the extension does not report as started");
        assertEquals("unit-artemis", EXTENSION.getBrokerName(), "the broker name of the configuration");
        assertEquals(List.of(QUEUE, QUEUE_OTHER), EXTENSION.getQueues(), "the fixture queues of the configuration");
        assertEquals(List.of(TOPIC), EXTENSION.getTopics(), "the fixture topics of the configuration");
    }

    @Test
    @Order(2)
    @DisplayName("a JMS round trip over the endpoint delivers what the extension sent")
    void jmsRoundTripOverTheEndpoint() throws Exception {
        EXTENSION.send(QUEUE, "first");
        EXTENSION.send(QUEUE, "second");
        for (final var body : List.of("first", "second")) {
            final var message = EXTENSION.receive(QUEUE, RECEIVE_TIMEOUT_MILLIS);
            assertNotNull(message, () -> "no message of " + body + " on the queue of the endpoint");
            assertEquals(body, message.getText(), "the message of " + body + ", read back over the endpoint");
        }
        // The topic, on a connection of the test itself: a subscriber that exists before the publish, the shape a
        // consumer of a topic has to take.
        try (final var connection = EXTENSION.connectionFactory().createConnection();
                final var session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
                final var consumer = session.createConsumer(new ActiveMQTopic(TOPIC))) {
            connection.start();
            EXTENSION.publish(TOPIC, "published");
            final var message = consumer.receive(RECEIVE_TIMEOUT_MILLIS);
            assertNotNull(message, "no message on the topic of the endpoint");
            final var text = assertInstanceOf(TextMessage.class, message, "not a text message on the topic");
            assertEquals("published", text.getText(), "the message published to the topic of the endpoint");
        }
    }

    @Test
    @Order(3)
    @DisplayName("a second start() keeps the single broker and its messages")
    void repeatedStartKeepsTheSingleBroker() throws Exception {
        final var port = EXTENSION.getListenPort();
        EXTENSION.send(QUEUE, "kept");
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "start() did not count the repeated call");
        assertEquals(port, EXTENSION.getListenPort(), "the repeated start() moved the listener off port " + port);
        final var message = EXTENSION.receive(QUEUE, RECEIVE_TIMEOUT_MILLIS);
        assertNotNull(message, "the repeated start() reset the queue of the running broker");
        assertEquals("kept", message.getText(),
                "the message of the running broker, read back after the repeated start");
    }

    @Test
    @Order(4)
    @DisplayName("stop() closes the transport acceptor")
    void stopClosesTheEndpoint() throws Exception {
        final var brokerUrl = EXTENSION.brokerUrl();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertThrows(IllegalStateException.class, EXTENSION::connection,
                "the extension hands out a connection after stop()");
        // A plain client of the endpoint of the stopped broker: nothing of the extension is involved here.
        assertThrows(JMSException.class, () -> new ActiveMQConnectionFactory(brokerUrl).createConnection(),
                () -> "a broker is still answering on " + brokerUrl);
        EXTENSION.stop();
    }

    @Test
    @Order(5)
    @DisplayName("a start() after stop() brings the endpoint back, empty")
    void startAfterStopBringsTheEndpointBack() throws Exception {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() after stop() did not start");
        assertEquals(3, EXTENSION.getStartCount(), "start() after stop() was not the third call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the new broker does not report a port: " + EXTENSION.brokerUrl());
        // The broker of the extension is non-persistent: the messages of the previous run went with it.
        assertNull(EXTENSION.receive(QUEUE, 2000),
                "the new broker kept the messages of the previous one, with persistence off");
    }

    @Test
    @Order(6)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        final var name = ArtemisTestBootableExtension.class.getName();
        final var port = EXTENSION.getListenPort();
        EXTENSION.stop();
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        assertTrue(markers.contains(ArtemisTestBootableExtension.START_MARKER + ' ' + name + " startCount=1")
                && markers.contains("brokerUrl=tcp://127.0.0.1:" + port) && markers.contains("name=unit-artemis"),
                () -> "no start marker of the first start in " + MARKER_FILE + ": " + markers);
        assertTrue(
                markers.contains("persistent=false queues=[" + QUEUE + ", " + QUEUE_OTHER + "] topics=[" + TOPIC + ']'),
                () -> "the start marker does not report the fixture destinations: " + markers);
        assertTrue(
                markers.contains(ArtemisTestBootableExtension.START_MARKER + ' ' + name + " startCount=2")
                        && markers.contains("already running on tcp://"),
                () -> "the repeated start() is not reported as a no-op: " + markers);
        assertTrue(markers.contains(ArtemisTestBootableExtension.STOP_MARKER + ' ' + name + " brokerUrl=tcp://"),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
        assertTrue(
                markers.contains(
                        ArtemisTestBootableExtension.STOP_MARKER + ' ' + name + " no Artemis broker was running"),
                () -> "the stop() of a stopped extension is not reported: " + markers);
        assertTrue(markers.contains(ArtemisTestBootableExtension.START_MARKER + ' ' + name + " startCount=3"),
                () -> "the start() after stop() is not reported: " + markers);
    }

    @AfterAll
    static void ensureServerIsShutDown() {
        // Idempotent: a second stop() only reports that no broker was running.
        EXTENSION.stop();
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: a free port, the broker name,
     * the fixture destinations and the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(ArtemisTestBootableExtension.PORT_PROPERTY,
                String.valueOf(ArtemisTestBootableExtension.DEFAULT_PORT));
        properties.setProperty(ArtemisTestBootableExtension.NAME_PROPERTY, "unit-artemis");
        properties.setProperty(ArtemisTestBootableExtension.QUEUES_PROPERTY, QUEUE + ", " + QUEUE_OTHER);
        properties.setProperty(ArtemisTestBootableExtension.TOPICS_PROPERTY, TOPIC);
        properties.setProperty(ArtemisTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }
}
