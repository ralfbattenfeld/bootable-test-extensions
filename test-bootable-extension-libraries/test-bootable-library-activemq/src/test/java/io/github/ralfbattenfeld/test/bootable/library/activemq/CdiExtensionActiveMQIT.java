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
import java.util.Properties;

import jakarta.jms.Session;
import jakarta.jms.TextMessage;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.command.ActiveMQQueue;
import org.apache.activemq.command.ActiveMQTopic;
import org.apache.openejb.junit5.ExtensionMode;
import org.apache.openejb.junit5.RunWithApplicationComposer;
import org.apache.openejb.testing.CdiExtensions;
import org.apache.openejb.testing.Classes;
import org.apache.openejb.testing.Configuration;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The ActiveMQ library of this module, running as a bean of a real Jakarta EE deployment: the TomEE
 * {@link RunWithApplicationComposer ApplicationComposer} of JUnit 5 boots a container in the test JVM and composes an
 * application out of {@link ActiveMQTestBootableExtension}, with {@link TestBootableCdiExtension} of the CDI module
 * registered as a portable CDI extension of that application.
 * <p>
 * Nothing in this test calls {@link ActiveMQTestBootableExtension#start(Properties)}: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the deployment and starts
 * them, so by the first test line of this class the deployment has already started the broker - bound its transport
 * connector and created the fixture queues and topics of {@link ActiveMQTestBootableExtension#QUEUES_PROPERTY} and
 * {@link ActiveMQTestBootableExtension#TOPICS_PROPERTY} - with the configuration this test passed as
 * {@link #configuration()}. The test then injects the bean of the deployment and runs real JMS transactions over the
 * endpoint the extension reports, with plain JMS clients - the ones a deployment builds from
 * {@link ActiveMQTestBootableExtension#connectionFactory()} - as the witnesses.
 * <p>
 * This is the same pair - the CDI extension and this library - that a bootable JAR runs, only without WildFly: the
 * composer boots the container in-process, which makes the endpoint and the injected bean observable from the test. Run
 * it with {@code mvn verify} (it is an IT, the container boot and the broker cost a second).
 * <p>
 * {@code @TestInstance(PER_CLASS)} belongs to {@link ExtensionMode#PER_ALL} here: the composer boots one container for
 * the class and injects the deployment bean into the test instance, so it needs one test instance for the whole class.
 */
@RunWithApplicationComposer(mode = ExtensionMode.PER_ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Classes(cdi = true, value = ActiveMQTestBootableExtension.class)
@CdiExtensions(TestBootableCdiExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// public, not package-private: the composer invokes the @Configuration method of the test class reflectively, from its
// own package, and reflection refuses to invoke a member of a class that is not accessible to it
public class CdiExtensionActiveMQIT {

    /** The marker file of this run; see {@link ActiveMQTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "cdi-activemq-markers.txt");

    /** The fixture queues of the deployment, with a space, to prove the trim of the extension. */
    private static final String QUEUES = "deploy-requests, receipts";

    private static final String QUEUE = "deploy-requests";

    private static final String QUEUE_OTHER = "receipts";

    private static final String TOPIC = "deployments";

    /**
     * The broker name of the deployment that is not the default of the extension, to prove the configuration arrived.
     */
    private static final String BROKER_NAME = "cdi-it-activemq";

    /** The messages this test sends over the endpoint of the deployment. */
    private static final List<String> MESSAGES = List.of("deployed", "scaled", "removed");

    /** How long a client of the broker of the deployment may wait; an embedded broker answers in milliseconds. */
    private static final long RECEIVE_TIMEOUT_MILLIS = 10_000;

    /** The probe value this test puts into the configuration of the deployment. */
    private static final String PROBE = "cdi-activemq-it";

    static {
        // The container boots in the beforeAll() of the composer extension, which runs BEFORE any @BeforeAll method of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties
        // at that point. So the configuration belongs into the initialisation of the test class, which the JVM
        // guarantees to have finished before the first callback of the extension - and the marker file of this run is
        // deleted here for the same reason: the deployment creates it as part of its boot.
        System.setProperty("test.bootable." + ActiveMQTestBootableExtension.PORT_PROPERTY,
                String.valueOf(ActiveMQTestBootableExtension.DEFAULT_PORT));
        System.setProperty("test.bootable." + ActiveMQTestBootableExtension.NAME_PROPERTY, BROKER_NAME);
        System.setProperty("test.bootable." + ActiveMQTestBootableExtension.QUEUES_PROPERTY, QUEUES);
        System.setProperty("test.bootable." + ActiveMQTestBootableExtension.TOPICS_PROPERTY, TOPIC);
        System.setProperty(ActiveMQTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        delete(MARKER_FILE);
    }

    /**
     * The bean of the composed deployment, injected by the container: the same object the CDI extension started,
     * obtained the way a test in a deployment obtains it - which is what makes the assertions below assertions about
     * the ActiveMQ broker of a deployment, not about a broker this test constructed.
     */
    @Inject
    ActiveMQTestBootableExtension activeMQ;

    /**
     * The configuration of the composed application. The composer publishes these properties as the JVM system
     * properties of the running container, which is exactly where {@link TestBootableCdiExtension} reads its extension
     * configuration from: the {@code test.bootable.} prefix is stripped there, so {@code test.bootable.activemq.name}
     * arrives at the extension as {@code activemq.name}.
     */
    @Configuration
    public Properties configuration() {
        final var properties = new Properties();
        properties.setProperty("test.bootable." + ActiveMQTestBootableExtension.PORT_PROPERTY,
                String.valueOf(ActiveMQTestBootableExtension.DEFAULT_PORT));
        properties.setProperty("test.bootable." + ActiveMQTestBootableExtension.NAME_PROPERTY, BROKER_NAME);
        properties.setProperty("test.bootable." + ActiveMQTestBootableExtension.QUEUES_PROPERTY, QUEUES);
        properties.setProperty("test.bootable." + ActiveMQTestBootableExtension.TOPICS_PROPERTY, TOPIC);
        properties.setProperty(ActiveMQTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        properties.setProperty("test.bootable.it.marker", PROBE);
        return properties;
    }

    @Test
    @Order(1)
    void cdiExtensionOfTheDeploymentStartedTheActiveMQExtension() {
        assertNotNull(activeMQ, "the deployment has no ActiveMQTestBootableExtension bean to inject");
        assertTrue(activeMQ.isStarted(), "the CDI extension did not start the ActiveMQ extension of the deployment");
        assertEquals(1, activeMQ.getStartCount(), "the deployment started the ActiveMQ extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(ActiveMQTestBootableExtension.class, activeMQ.getClass(),
                "the injected ActiveMQ extension is not a container-managed bean: " + activeMQ.getClass().getName());
        assertTrue(activeMQ.getListenPort() > 0,
                () -> "the broker of the deployment listens on no port: " + activeMQ.brokerUrl());
        assertTrue(activeMQ.brokerUrl().startsWith("tcp://127.0.0.1:"),
                () -> "the endpoint of the deployment is not the loopback connector: " + activeMQ.brokerUrl());
        assertTrue(activeMQ.broker().isStarted(), "the broker bean of the deployment does not report as started");
        assertEquals(BROKER_NAME, activeMQ.getBrokerName(), "the broker name of the deployment configuration");
        assertEquals(List.of(QUEUE, QUEUE_OTHER), activeMQ.getQueues(),
                "the fixture queues of the deployment configuration");
        assertEquals(List.of(TOPIC), activeMQ.getTopics(), "the fixture topics of the deployment configuration");
    }

    @Test
    @Order(2)
    void deploymentCanSendAndReceiveOnTheFixtureQueue() throws Exception {
        for (final var message : MESSAGES) {
            activeMQ.send(QUEUE, message);
        }
        for (final var message : MESSAGES) {
            final var received = activeMQ.receive(QUEUE, RECEIVE_TIMEOUT_MILLIS);
            assertNotNull(received, () -> "no message of " + message + " on the queue of the deployment");
            assertEquals(message, received.getText(),
                    "the messages of the deployment, read back over the endpoint of its broker");
        }
    }

    @Test
    @Order(3)
    void aPlainClientUsesTheConnectionFactoryOfTheDeployment() throws Exception {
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
            assertNotNull(message, "a plain client of the endpoint of the deployment did not receive its own message");
            final var text = assertInstanceOf(TextMessage.class, message, "not a text message");
            assertEquals("written by a plain client", text.getText(),
                    "the message of the plain client, read back over the endpoint of the deployment");
        }
    }

    @Test
    @Order(4)
    void aPlainSubscriberReceivesThePublishedTopicMessage() throws Exception {
        // The topic of the deployment, on a subscriber of the test: a consumer of a topic has to exist before the
        // publish, the shape a real subscriber of a bootable JAR takes.
        final var factory = new ActiveMQConnectionFactory(activeMQ.brokerUrl());
        try (final var connection = factory.createConnection();
                final var session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
                final var consumer = session.createConsumer(new ActiveMQTopic(TOPIC))) {
            connection.start();
            activeMQ.publish(TOPIC, "published by the deployment");
            final var message = consumer.receive(RECEIVE_TIMEOUT_MILLIS);
            assertNotNull(message, "no message on the topic of the deployment");
            final var text = assertInstanceOf(TextMessage.class, message, "not a text message on the topic");
            assertEquals("published by the deployment", text.getText(),
                    "the message published to the topic of the deployment");
        }
    }

    @Test
    @Order(5)
    void deploymentConfigurationReachedTheExtension() throws IOException {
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
                "the start marker does not report the non-persistent broker of the deployment: " + markers);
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
