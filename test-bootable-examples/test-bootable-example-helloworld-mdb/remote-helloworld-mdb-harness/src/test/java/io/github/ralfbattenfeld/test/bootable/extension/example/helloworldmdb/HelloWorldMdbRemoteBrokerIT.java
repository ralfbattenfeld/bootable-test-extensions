package io.github.ralfbattenfeld.test.bootable.extension.example.helloworldmdb;

import static io.github.ralfbattenfeld.test.bootable.extension.example.helloworldmdb.HelloWorldMdbRemoteBrokerIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.helloworldmdb.HelloWorldMdbRemoteBrokerIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.helloworldmdb.HelloWorldMdbRemoteBrokerIT.MANAGEMENT_PORT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.WildFlyCli;
import io.github.ralfbattenfeld.test.bootable.library.artemis.ArtemisTestBootableExtension;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly quickstart remote-helloworld-mdb as an integration test: the quickstart - a servlet that sends five
 * messages to a JMS queue or a topic and message-driven beans that consume them - runs on the bootable JAR this module
 * builds, against the embedded Artemis broker this test starts, with no Docker broker, no managed server and no manual
 * CLI step in between.
 * <p>
 * The quickstart normally reaches its remote-broker state by hand: a Docker Artemis broker on port 61616, a live
 * WildFly server and the configure-remote-broker.cli script against it. This test replaces those three manual steps one
 * for one, with one deliberate difference in where the broker runs:
 * <ul>
 * <li><b>The broker</b> - the embedded Artemis broker of the {@link ArtemisTestBootableExtension} library runs in
 * <em>this</em> JVM, the JVM of the test, and not in the deployment of the bootable server. That is not a convenience
 * but a necessity: the broker's internal queues are jctools queues, and jctools needs {@code sun.misc.Unsafe}, which
 * the WildFly deployment classloader - a JBoss Modules {@code ModuleClassLoader} - cannot load. A broker started inside
 * a deployment fails every queue creation with a {@code NoClassDefFoundError} that reaches the client only as an empty
 * {@code INTERNAL_ERROR}; started in the plain JVM of the test the broker has no such restriction. The test pins its
 * port to 61616 - the port the quickstart's CLI script hardcodes - and pre-creates the queue and the topic, because the
 * resource adapter of the script runs with {@code enable-amq1-prefix=false}: the MDB lookups
 * ({@code queue/HELLOWORLDMDBQueue}, {@code topic/HELLOWORLDMDBTopic}) resolve against the broker itself.</li>
 * <li><b>The server configuration</b> - the galleon layers of the bootable JAR provision the parts of the script the
 * server already carries: the outbound socket binding to localhost:61616 and the {@code remote-connector} (the
 * remote-activemq layer). What is left of the script - the pooled connection factory to the remote broker and the two
 * defaults that make it the resource adapter of the EJBs and of the JMS injections - is replayed through the WildFly
 * CLI in {@link #startBrokerThenConfigureAndDeploy()}, the operations of the script verbatim.</li>
 * <li><b>The deployment</b> - the unmodified quickstart WAR deploys through {@code cli.execute("deploy ...")}, the same
 * command the jboss-cli console runs; the command blocks until the deployment has started, the message-driven beans
 * activated against the broker - which they can now do, because the broker is up and able to create their queues.</li>
 * </ul>
 * The assertions are the ones of the quickstart's own BasicRuntimeIT - the servlet's response lines - extended by what
 * the quickstart leaves to the server log: that the message-driven beans really consumed the messages. Named *IT so
 * failsafe runs it in the integration-test phase, after the wildfly-maven-plugin has produced the bootable JAR in the
 * package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("remote-helloworld-mdb quickstart on a bootable server with an Artemis broker in the test JVM")
class HelloWorldMdbRemoteBrokerIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/remote-helloworld-mdb-harness-bootable.jar";
    static final String INSTALL_DIR = "target/bootable-install";
    static final int MANAGEMENT_PORT = 9990;

    /** The port the quickstart's remote-broker configuration hardcodes; the broker of this test listens on it. */
    private static final String BROKER_PORT = "61616";

    /** The queue and the topic the quickstart uses; the broker binds them as address infos on start. */
    private static final String QUEUE = "HelloWorldMDBQueue";
    private static final String TOPIC = "HelloWorldMDBTopic";

    /** The quickstart WAR the before-all deploys; built by the sibling module of the aggregator. */
    private static final String APP_WAR = "../remote-helloworld-mdb/target/remote-helloworld-mdb.war";

    /** The servlet of the quickstart, on the default HTTP port of the server. */
    private static final String APP_BASE_URL = "http://localhost:8080/remote-helloworld-mdb";

    /**
     * The server log of the provisioned server: the MDB consumption assertions read it, as a reader of the log would in
     * the manual run of the quickstart.
     */
    private static final Path SERVER_LOG = Path.of(INSTALL_DIR, "standalone", "log", "server.log");

    /** How long a message-driven bean may take to consume the messages of a test. */
    private static final Duration CONSUMPTION_TIMEOUT = Duration.ofSeconds(30);

    /**
     * How long the topic round trip as a whole may take: a topic message reaches only the subscriptions that exist when
     * it is published, so the test waits for the subscription of the topic MDB and republishes while the consumed line
     * does not show up - see {@link #topicRoundTrip()}.
     */
    private static final Duration TOPIC_ROUND_TRIP_TIMEOUT = Duration.ofSeconds(90);

    /** The embedded broker of this test JVM - started before the deployment, stopped after the tests. */
    private static ArtemisTestBootableExtension broker;

    /**
     * Starts the broker in this JVM, then replays the steps of configure-remote-broker.cli this server still needs,
     * then deploys the quickstart. The before-all opens its own CLI session - the injected {@link WildFlyCli}
     * parameters belong to the test methods - and closes it with the block; every operation fails the class through a
     * WildFlyCliException if the server rejects it, so a broken replay never reaches a test.
     */
    @BeforeAll
    static void startBrokerThenConfigureAndDeploy() {
        broker = new ArtemisTestBootableExtension();
        final var config = new Properties();
        config.setProperty(ArtemisTestBootableExtension.PORT_PROPERTY, BROKER_PORT);
        config.setProperty(ArtemisTestBootableExtension.QUEUES_PROPERTY, QUEUE);
        config.setProperty(ArtemisTestBootableExtension.TOPICS_PROPERTY, TOPIC);
        broker.start(config);
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT)) {
            // The pooled connection factory to the remote broker, as in the script: the artemis connector of the
            // provisioned server, enable-amq1-prefix=false so the destination names of the quickstart resolve
            // against the broker as they are, and the admin/admin credentials the script uses.
            cli.execute("/subsystem=messaging-activemq/pooled-connection-factory=RemoteConnectionFactory:add("
                    + "connectors=[artemis],"
                    + "entries=[java:jboss/RemoteConnectionFactory,java:jboss/exported/jms/RemoteConnectionFactory],"
                    + "enable-amq1-prefix=false,user=admin,password=admin)");
            // The resource adapter of the EJBs (the message-driven beans of the quickstart) and the default JMS
            // connection factory (the JMSContext injection of the servlet) are both the factory to the broker.
            cli.execute(
                    "/subsystem=ejb3:write-attribute(name=default-resource-adapter-name,value=RemoteConnectionFactory)");
            cli.execute(
                    "/subsystem=ee/service=default-bindings:write-attribute(name=jms-connection-factory,value=java:jboss/RemoteConnectionFactory)");
            // The quickstart WAR deploys last, so its message-driven beans activate against the broker that is
            // already up; 'deploy' blocks until the deployment has started.
            cli.execute("deploy " + APP_WAR);
        }
    }

    /** Stops the broker of this JVM again; the server is stopped by the extension after the tests. */
    @AfterAll
    static void stopBroker() {
        if (broker != null) {
            broker.stop();
            broker = null;
        }
    }

    @Test
    @Order(1)
    @DisplayName("the servlet sends five messages to the queue and the MDB consumes them")
    void queueRoundTrip() throws Exception {
        final var body = get("/HelloWorldMDBServletClient");
        // The response lines of the quickstart's BasicRuntimeIT: the five messages the servlet sent.
        assertTrue(body.contains("Message (4): This is message 5"), () -> "unexpected servlet response: " + body);
        // What the quickstart leaves to the server log: the MDB of the queue consumed the messages. The messages of
        // one queue are consumed in order, so the fifth line proves all five arrived. Unlike a topic, a queue holds
        // its messages until a consumer takes them, so one GET is enough here.
        if (!awaitLogEntry("Received Message from queue: This is message 5", CONSUMPTION_TIMEOUT)) {
            fail("the server did not log 'Received Message from queue: This is message 5' within "
                    + CONSUMPTION_TIMEOUT.toSeconds() + " s; " + SERVER_LOG + " ends with: " + logTail());
        }
    }

    @Test
    @Order(2)
    @DisplayName("the servlet sends five messages to the topic and the MDB consumes them")
    void topicRoundTrip() throws Exception {
        // A topic delivers a message only to the subscriptions that exist when it is published: the subscription of
        // the topic MDB is non-durable (clientID=null, durable=false) and the broker of this test keeps nothing on
        // disk, so a message published before the subscription is bound on the broker is lost for good - the MDB
        // activation still in flight, or the resource adapter reconnecting after a dropped connection, silently
        // swallows the messages of one GET (this is what made the first version of this test flaky: the log of a
        // failing run ends with the resource adapter reconnecting right at the timeout). The test therefore waits
        // for the subscription on the broker - which runs in this JVM and can be queried - before it publishes, and
        // hits the servlet again while the consumed line does not show up, the way a person running the quickstart
        // by hand refreshes the page and reads the log.
        final var deadline = System.nanoTime() + TOPIC_ROUND_TRIP_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!awaitTopicSubscription(deadline)) {
                break;
            }
            final var body = get("/HelloWorldMDBServletClient?topic");
            assertTrue(body.contains("Message (4): This is message 5"), () -> "unexpected servlet response: " + body);
            if (awaitLogEntry("Received Message from topic: This is message 5", CONSUMPTION_TIMEOUT)) {
                return;
            }
        }
        fail("the topic MDB did not log 'Received Message from topic: This is message 5' within "
                + TOPIC_ROUND_TRIP_TIMEOUT.toSeconds() + " s; " + SERVER_LOG + " ends with: " + logTail());
    }

    @Test
    @Order(3)
    @DisplayName("the deployed quickstart WAR shows up in the management model of the running server")
    void deployedWarIsVisible(WildFlyCli cli) {
        // The injected CLI of the test method: the deployment the before-all made is part of the server model.
        assertTrue(cli.execute("ls /deployment").contains("remote-helloworld-mdb.war"));
    }

    /** The GET of the servlet, with the status check of the quickstart's own test. */
    private static String get(final String path) throws IOException, InterruptedException {
        try (final var client = HttpClient.newHttpClient()) {
            final var response = client.send(HttpRequest.newBuilder(URI.create(APP_BASE_URL + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), () -> "GET " + path + " responded with " + response.statusCode());
            return response.body();
        }
    }

    /**
     * Polls the server log until the entry of a consumed message shows up in it, and reports whether it did within the
     * timeout. The log is the only place the quickstart reports its MDB consumption, so the test reads it the way a
     * person running the quickstart by hand would.
     */
    private static boolean awaitLogEntry(final String entry, final Duration timeout)
            throws IOException, InterruptedException {
        final var deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.readString(SERVER_LOG).contains(entry)) {
                return true;
            }
            Thread.sleep(250);
        }
        return false;
    }

    /**
     * Polls the broker of this JVM - the test and the broker share it - until the topic address carries at least one
     * binding: the non-durable subscription the activation of the topic MDB creates when it registers its consumer.
     * Until that binding exists, a message published to the topic is delivered to nobody and dropped.
     */
    private static boolean awaitTopicSubscription(final long deadlineNanos) throws InterruptedException {
        while (System.nanoTime() < deadlineNanos) {
            try {
                if (!broker.broker().bindingQuery(SimpleString.of(TOPIC)).getQueueNames().isEmpty()) {
                    return true;
                }
            } catch (final Exception ex) {
                throw new IllegalStateException("cannot query the bindings of the broker for the topic " + TOPIC, ex);
            }
            Thread.sleep(250);
        }
        return false;
    }

    /** The tail of the server log, what a failing assertion shows of the log. */
    private static String logTail() throws IOException {
        final var log = Files.readString(SERVER_LOG);
        return log.substring(Math.max(0, log.length() - 500));
    }
}
