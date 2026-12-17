package io.github.ralfbattenfeld.test.bootable.extension.example.messagingclustering;

import static io.github.ralfbattenfeld.test.bootable.extension.example.messagingclustering.MessagingClusteringSingletonIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.messagingclustering.MessagingClusteringSingletonIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.messagingclustering.MessagingClusteringSingletonIT.MANAGEMENT_PORT;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly quickstart messaging-clustering-singleton as an integration test: the quickstart - a servlet that sends
 * five messages to a JMS queue or a topic and message-driven beans that consume them, the topic one configured as a
 * clustered singleton through the delivery group of its jboss-ejb3.xml - runs on the bootable JAR this module builds,
 * against the embedded Artemis broker this test starts, with no Docker, no managed server and no manual CLI step in
 * between.
 * <p>
 * The quickstart normally reaches its state by hand: a WildFly server built from the full standalone.xml - with the
 * internal Artemis broker (server=default) - and {@code install-standalone.cli} against it, which sets the cluster
 * password and registers the mdb delivery group {@code my-mdb-delivery-group} the topic MDB references; two servers
 * then demonstrate that the delivery group lets exactly one of them consume the messages. This test replaces the manual
 * steps with one deliberate divergence and one documented limitation:
 * <ul>
 * <li><b>The broker</b> - the embedded Artemis broker of the {@link ArtemisTestBootableExtension} library runs in
 * <em>this</em> JVM, the JVM of the test, and not in the deployment of the bootable server, and not as the internal
 * broker of a server=default pod: the broker's internal queues are jctools queues, and jctools needs
 * {@code sun.misc.Unsafe}, which the WildFly deployment classloader - a JBoss Modules {@code ModuleClassLoader} -
 * cannot load. A broker started inside a deployment fails every queue creation with a {@code NoClassDefFoundError} that
 * reaches the client only as an empty {@code INTERNAL_ERROR}; started in the plain JVM of the test the broker has no
 * such restriction. The test pins its port to 61616 - the port the remote-activemq connector of the provisioned server
 * points at - and pre-creates the queue and the topic, because the resource adapter of the replay runs with
 * {@code enable-amq1-prefix=false}: the MDB lookups ({@code queue/HelloWorldMDBQueue},
 * {@code topic/HelloWorldMDBTopic}) resolve against the broker itself.</li>
 * <li><b>The server configuration</b> - the galleon layers of the bootable JAR provision the parts the provisioned
 * server already carries: the outbound socket binding to localhost:61616 and the {@code remote-connector} (the
 * remote-activemq layer). What is left of {@code install-standalone.cli} - the delivery group
 * {@code my-mdb-delivery-group} with {@code active=true}, the operation that gives the topic MDB its clustered
 * singleton behaviour - is replayed through the WildFly CLI in {@link #startBrokerThenConfigureAndDeploy()}, plus the
 * pooled connection factory to the broker and the two defaults that make it the resource adapter of the EJBs and of the
 * JMS injections. The galleon layer singleton-local puts the singleton service target on the server the jboss-ejb3.xml
 * of the quickstart - clustered-singleton for every MDB - needs; on a single node the singleton is local to the node.
 * The cluster-password operation of the script does not apply: it belongs to the server=default pod of the internal
 * broker, which the provisioned server does not carry and this single-node harness does not need.</li>
 * <li><b>The deployment</b> - the quickstart WAR deploys through {@code cli.execute("deploy ...")}, the same command
 * the jboss-cli console runs; the command blocks until the deployment has started, the message-driven beans activated
 * against the broker and the delivery group - which they can now do, because the delivery group and the broker are both
 * in place.</li>
 * <li><b>The limitation</b> - the singleton behaviour of a delivery group shows itself across several servers of a
 * cluster: exactly one of them consumes the messages. This harness runs one server, so the test asserts the delivery
 * group is registered and active in the management model and that the singleton-configured topic MDB consumes its
 * messages; the split across two servers is the two-server scenario of the quickstart's own README.</li>
 * </ul>
 * The assertions are the ones of the quickstart's own BasicRuntimeIT - the servlet's response lines - extended by what
 * the quickstart leaves to the server log: that the message-driven beans really consumed the messages. Named *IT so
 * failsafe runs it in the integration-test phase, after the wildfly-maven-plugin has produced the bootable JAR in the
 * package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("messaging-clustering-singleton quickstart on a bootable server with an Artemis broker in the test JVM")
class MessagingClusteringSingletonIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/messaging-clustering-singleton-harness-bootable.jar";
    static final String INSTALL_DIR = "target/bootable-install";
    static final int MANAGEMENT_PORT = 9990;

    /**
     * The port the remote-activemq connector of the provisioned server points at; the broker of this test listens on
     * it.
     */
    private static final String BROKER_PORT = "61616";

    /** The queue and the topic the quickstart uses; the broker binds them as address infos on start. */
    private static final String QUEUE = "HelloWorldMDBQueue";
    private static final String TOPIC = "HelloWorldMDBTopic";

    /** The mdb delivery group the quickstart's jboss-ejb3.xml references and install-standalone.cli registers. */
    private static final String DELIVERY_GROUP = "my-mdb-delivery-group";

    /** The quickstart WAR the before-all deploys; built by the sibling module of the aggregator. */
    private static final String APP_WAR = "../messaging-clustering-singleton/target/messaging-clustering-singleton.war";

    /** The servlet of the quickstart, on the default HTTP port of the server. */
    private static final String APP_BASE_URL = "http://localhost:8080/messaging-clustering-singleton";

    /**
     * The server log of the provisioned server: the MDB consumption assertions read it, as a reader of the log would in
     * the manual run of the quickstart.
     */
    private static final Path SERVER_LOG = Path.of(INSTALL_DIR, "standalone", "log", "server.log");

    /** How long a message-driven bean may take to consume the messages of a test. */
    private static final Duration CONSUMPTION_TIMEOUT = Duration.ofSeconds(30);

    /** The embedded broker of this test JVM - started before the deployment, stopped after the tests. */
    private static ArtemisTestBootableExtension broker;

    /**
     * Starts the broker in this JVM, then replays the steps of install-standalone.cli the provisioned server still
     * needs - the clustered-singleton delivery group - plus the connection factory and the defaults the quickstart's
     * resource adapters rely on, then deploys the quickstart. The before-all opens its own CLI session - the injected
     * {@link WildFlyCli} parameters belong to the test methods - and closes it with the block; every operation fails
     * the class through a WildFlyCliException if the server rejects it, so a broken replay never reaches a test.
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
            // The clustered-singleton delivery group of the quickstart, as in install-standalone.cli: the topic MDB
            // references it through its jboss-ejb3.xml, and it must be registered before the WAR deploys. The
            // enable-delivery-group-standalone.cli script toggles the same attribute again; active=true here covers
            // both.
            cli.execute("/subsystem=ejb3/mdb-delivery-group=" + DELIVERY_GROUP + ":add(active=true)");
            // The pooled connection factory to the broker: the artemis connector of the provisioned server,
            // enable-amq1-prefix=false so the destination names of the quickstart resolve against the broker as they
            // are.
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
            // already up and the delivery group that is already registered; 'deploy' blocks until the deployment has
            // started.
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
        // one queue are consumed in order, so the fifth line proves all five arrived.
        awaitLogEntry("Received Message from queue: This is message 5");
    }

    @Test
    @Order(2)
    @DisplayName("the servlet sends five messages to the topic and the singleton-configured MDB consumes them")
    void topicRoundTrip() throws Exception {
        final var body = get("/HelloWorldMDBServletClient?topic=true");
        assertTrue(body.contains("Message (4): This is message 5"), () -> "unexpected servlet response: " + body);
        awaitLogEntry("Received Message from topic: This is message 5");
    }

    @Test
    @Order(3)
    @DisplayName("the clustered-singleton delivery group of the quickstart is registered and active on the server")
    void deliveryGroupIsRegistered(WildFlyCli cli) {
        // The injected CLI of the test method: the delivery group the before-all registered through install-
        // standalone.cli's operation is part of the server model, active as the script registers it. The split of
        // the consumption across two servers of a cluster - the behaviour the delivery group gives - is out of
        // scope of this single-server harness; see the class documentation.
        final var model = cli
                .execute("/subsystem=ejb3/mdb-delivery-group=" + DELIVERY_GROUP + ":read-attribute(name=active)");
        assertTrue(model.contains("\"result\" => true"),
                () -> "the delivery group is not active in the management model: " + model);
    }

    @Test
    @Order(4)
    @DisplayName("the deployed quickstart WAR shows up in the management model of the running server")
    void deployedWarIsVisible(WildFlyCli cli) {
        // The injected CLI of the test method: the deployment the before-all made is part of the server model.
        assertTrue(cli.execute("ls /deployment").contains("messaging-clustering-singleton.war"));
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
     * Polls the server log until the entry of a consumed message shows up in it, and fails the test with the tail of
     * the log when the consumption did not happen in time. The log is the only place the quickstart reports its MDB
     * consumption, so the test reads it the way a person running the quickstart by hand would.
     */
    private static void awaitLogEntry(final String entry) throws IOException, InterruptedException {
        final var deadline = System.nanoTime() + CONSUMPTION_TIMEOUT.toNanos();
        var log = "";
        while (System.nanoTime() < deadline) {
            log = Files.readString(SERVER_LOG);
            if (log.contains(entry)) {
                return;
            }
            Thread.sleep(250);
        }
        fail("the server did not log '" + entry + "' within " + CONSUMPTION_TIMEOUT.toSeconds() + " s; " + SERVER_LOG
                + " ends with: " + log.substring(Math.max(0, log.length() - 500)));
    }
}
