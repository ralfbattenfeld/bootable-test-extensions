package io.github.ralfbattenfeld.test.bootable.library.activemq;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.command.ActiveMQQueue;
import org.apache.activemq.command.ActiveMQTopic;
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
 * The Weld twin of {@link CdiExtensionActiveMQIT}: the same ActiveMQ library and the same
 * {@link TestBootableCdiExtension} portable extension, but in a Weld SE container instead of a TomEE OpenEJB one.
 * {@link WeldJunit5Extension} boots the Weld container in the test JVM - once for the whole class,
 * {@link TestInstance.Lifecycle#PER_CLASS} - from {@link #weld}, which registers {@link TestBootableCdiExtension} as
 * the container's portable extension (the Weld counterpart of the composer's {@code @CdiExtensions}) and
 * {@link ActiveMQTestBootableExtension} as the bean of the container. The explicit registration is not optional: the
 * {@link WeldInitiator} of {@link WeldJunit5Extension} disables automatic discovery, and with it the service-loader
 * pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link ActiveMQTestBootableExtension#start(Properties)} either: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the container and starts
 * them, so by the first test line of this class the container has already started the broker - bound its transport
 * connector and created the fixture queues and topics of {@link ActiveMQTestBootableExtension#QUEUES_PROPERTY} and
 * {@link ActiveMQTestBootableExtension#TOPICS_PROPERTY} - with the configuration this test passed as JVM system
 * properties in its static initializer, which is exactly where {@link TestBootableCdiExtension#configuration()} reads
 * from. The test then injects the bean of the container and runs real JMS transactions over the endpoint the extension
 * reports, exactly like the OpenEJB twin does.
 * <p>
 * The point of the class is the container: the openejb-junit IT proves the extension works in TomEE OpenEJB, this one
 * proves the very same pair works in Weld (weld-junit-jupiter 6, Weld SE), so the modules are not welded to a single
 * CDI implementation. Run it with {@code mvn verify} (it is an IT, the container boot and the broker cost a second).
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeldCdiExtensionActiveMQIT {

    /** The Weld container of the class: the CDI portable extension and the ActiveMQ extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, ActiveMQTestBootableExtension.class)
            .build();

    /** The marker file of this run; see {@link ActiveMQTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-activemq-markers.txt");

    /** The fixture queues of the container, with a space, to prove the trim of the extension. */
    private static final String QUEUES = "deploy-requests, receipts";

    private static final String QUEUE = "deploy-requests";

    private static final String QUEUE_OTHER = "receipts";

    private static final String TOPIC = "deployments";

    /**
     * The broker name of the container that is not the default of the extension, to prove the configuration arrived.
     */
    private static final String BROKER_NAME = "weld-cdi-it-activemq";

    /**
     * The broker port of this run: not the port of the openejb-junit twin of this module, so the two runs cannot
     * collide on the port even though they run in the same JVM.
     */
    private static final int PORT = 16161;

    /** The messages this test sends over the endpoint of the container. */
    private static final List<String> MESSAGES = List.of("deployed", "scaled", "removed");

    /** How long a client of the broker of the container may wait; an embedded broker answers in milliseconds. */
    private static final long RECEIVE_TIMEOUT_MILLIS = 10_000;

    /** The probe value this test puts into the configuration of the container. */
    private static final String PROBE = "weld-cdi-activemq-it";

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the static initializer of the test class, and the marker file
        // of this run is deleted here for the same reason: the container creates it as part of its boot.
        System.setProperty("test.bootable." + ActiveMQTestBootableExtension.PORT_PROPERTY, Integer.toString(PORT));
        System.setProperty("test.bootable." + ActiveMQTestBootableExtension.NAME_PROPERTY, BROKER_NAME);
        System.setProperty("test.bootable." + ActiveMQTestBootableExtension.QUEUES_PROPERTY, QUEUES);
        System.setProperty("test.bootable." + ActiveMQTestBootableExtension.TOPICS_PROPERTY, TOPIC);
        System.setProperty(ActiveMQTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        delete(MARKER_FILE);
    }

    /**
     * The bean of the Weld container, injected by the extension: the same object the CDI extension started, obtained
     * the way a test in a deployment obtains it - which is what makes the assertions below assertions about the
     * ActiveMQ broker of a container, not about a broker this test constructed.
     */
    @Inject
    ActiveMQTestBootableExtension activeMQ;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheActiveMQExtension() {
        assertNotNull(activeMQ, "the container has no ActiveMQTestBootableExtension bean to inject");
        assertTrue(activeMQ.isStarted(), "the CDI extension did not start the ActiveMQ extension of the container");
        assertEquals(1, activeMQ.getStartCount(), "the container started the ActiveMQ extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(ActiveMQTestBootableExtension.class, activeMQ.getClass(),
                "the injected ActiveMQ extension is not a container-managed bean: " + activeMQ.getClass().getName());
        assertTrue(activeMQ.getListenPort() > 0,
                () -> "the broker of the container listens on no port: " + activeMQ.brokerUrl());
        assertTrue(activeMQ.brokerUrl().startsWith("tcp://127.0.0.1:"),
                () -> "the endpoint of the container is not the loopback connector: " + activeMQ.brokerUrl());
        assertTrue(activeMQ.broker().isStarted(), "the broker bean of the container does not report as started");
        assertEquals(BROKER_NAME, activeMQ.getBrokerName(), "the broker name of the container configuration");
        assertEquals(List.of(QUEUE, QUEUE_OTHER), activeMQ.getQueues(),
                "the fixture queues of the container configuration");
        assertEquals(List.of(TOPIC), activeMQ.getTopics(), "the fixture topics of the container configuration");
    }

    @Test
    @Order(2)
    void containerCanSendAndReceiveOnTheFixtureQueue() throws Exception {
        for (final var message : MESSAGES) {
            activeMQ.send(QUEUE, message);
        }
        for (final var message : MESSAGES) {
            final var received = activeMQ.receive(QUEUE, RECEIVE_TIMEOUT_MILLIS);
            assertNotNull(received, () -> "no message of " + message + " on the queue of the container");
            assertEquals(message, received.getText(),
                    "the messages of the container, read back over the endpoint of its broker");
        }
    }

    @Test
    @Order(3)
    void aPlainClientUsesTheConnectionFactoryOfTheContainer() throws Exception {
        // The code under test reaches the broker of the test the way a deployment does: a client built from
        // activeMQ.connectionFactory(), a producer and a consumer of a session of that connection, exactly as a
        // client of a bootable JAR builds them.
        final var factory = new ActiveMQConnectionFactory(activeMQ.brokerUrl());
        try (final var connection = factory.createConnection();
                final var session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
                final var consumer = session.createConsumer(new ActiveMQQueue(QUEUE_OTHER))) {
            connection.start();
            try (final var producer = session.createProducer(new ActiveMQQueue(QUEUE_OTHER))) {
                producer.send(session.createTextMessage("written by a plain client"));
            }
            final var message = consumer.receive(RECEIVE_TIMEOUT_MILLIS);
            assertNotNull(message, "a plain client of the endpoint of the container did not receive its own message");
            final var text = assertInstanceOf(TextMessage.class, message, "not a text message");
            assertEquals("written by a plain client", text.getText(),
                    "the message of the plain client, read back over the endpoint of the container");
        }
    }

    @Test
    @Order(4)
    void aPlainSubscriberReceivesThePublishedTopicMessage() throws Exception {
        // The topic of the container, on a subscriber of the test: a consumer of a topic has to exist before the
        // publish, the shape a real subscriber of a bootable JAR takes.
        final var factory = new ActiveMQConnectionFactory(activeMQ.brokerUrl());
        try (final var connection = factory.createConnection();
                final var session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
                final var consumer = session.createConsumer(new ActiveMQTopic(TOPIC))) {
            connection.start();
            activeMQ.publish(TOPIC, "published by the container");
            final var message = consumer.receive(RECEIVE_TIMEOUT_MILLIS);
            assertNotNull(message, "no message on the topic of the container");
            final var text = assertInstanceOf(TextMessage.class, message, "not a text message on the topic");
            assertEquals("published by the container", text.getText(),
                    "the message published to the topic of the container");
        }
    }

    @Test
    @Order(5)
    void containerConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = ActiveMQTestBootableExtension.START_MARKER + ' '
                + ActiveMQTestBootableExtension.class.getName();
        assertTrue(markers.contains(started + " startCount=1"),
                "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("brokerUrl=" + activeMQ.brokerUrl()),
                "the start marker has no endpoint of the running broker: " + markers);
        assertTrue(markers.contains("name=" + BROKER_NAME), "the start marker has no broker name: " + markers);
        assertTrue(markers.contains("persistent=false"),
                "the start marker does not report the non-persistent broker of the container: " + markers);
        assertTrue(markers.contains("queues=[" + QUEUE + ", " + QUEUE_OTHER + "] topics=[" + TOPIC + ']'),
                "the start marker does not report the created fixture destinations: " + markers);
    }

    private static void delete(final Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete " + path, ex);
        }
    }
}
