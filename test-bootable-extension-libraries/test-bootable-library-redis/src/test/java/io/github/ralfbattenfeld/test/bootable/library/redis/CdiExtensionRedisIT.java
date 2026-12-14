package io.github.ralfbattenfeld.test.bootable.library.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;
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
import redis.clients.jedis.Jedis;

/**
 * The Redis library of this module, running as a bean of a real Jakarta EE deployment: the TomEE
 * {@link RunWithApplicationComposer ApplicationComposer} of JUnit 5 boots a container in the test JVM and composes an
 * application out of {@link RedisTestBootableExtension}, with {@link TestBootableCdiExtension} of the CDI module
 * registered as a portable CDI extension of that application.
 * <p>
 * Nothing in this test calls {@link RedisTestBootableExtension#start(Properties)}: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the deployment and starts
 * them, so by the first test line of this class the deployment has already started the Redis server - with the
 * configuration this test passed as {@link #configuration()}. The test then injects the bean of the deployment and
 * stores and reads keys over the endpoint the extension reports: what a deployment stores really lands in the server
 * the extension runs, and the marker file the start left behind reports that endpoint.
 * <p>
 * This is the same pair - the CDI extension and this library - that a bootable JAR runs, only without WildFly: the
 * composer boots the container in-process, which makes the port, the endpoint and the injected bean observable from the
 * test. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 * <p>
 * {@code @TestInstance(PER_CLASS)} belongs to {@link ExtensionMode#PER_ALL} here: the composer boots one container for
 * the class and injects the deployment bean into the test instance, so it needs one test instance for the whole class.
 * With the default per-method lifecycle it refuses to start ("No test instances available for the given extension
 * context"), and per-each mode would restart the container - and the Redis server - for every test method.
 */
@RunWithApplicationComposer(mode = ExtensionMode.PER_ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Classes(cdi = true, value = RedisTestBootableExtension.class)
@CdiExtensions(TestBootableCdiExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// public, not package-private: the composer invokes the @Configuration method of the test class reflectively, from its
// own package, and reflection refuses to invoke a member of a class that is not accessible to it
public class CdiExtensionRedisIT {

    /** The marker file of this run; see {@link RedisTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "cdi-redis-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "cdi-redis-it";

    static {
        // The container boots in the beforeAll() of the composer extension, which runs BEFORE any @BeforeAll method of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the initialisation of the test class, which the JVM guarantees
        // to have finished before the first callback of the extension, and the marker file of this run is deleted here
        // for the same reason. configuration() passes the very same properties again as the composer configuration.
        System.setProperty("test.bootable." + RedisTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty(RedisTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        deleteMarkerFile();
    }

    /**
     * The bean of the composed deployment, injected by the container: the same object the CDI extension started,
     * obtained the way a test in a deployment obtains it - which is what makes the data assertions below assertions
     * about the Redis server of a deployment, not about a server this test constructed.
     */
    @Inject
    RedisTestBootableExtension redis;

    /**
     * The configuration of the composed application. The composer publishes these properties as the JVM system
     * properties of the running container, which is exactly where {@link TestBootableCdiExtension} reads its extension
     * configuration from: the {@code test.bootable.} prefix is stripped there, so {@code test.bootable.redis.port}
     * arrives at the extension as {@code redis.port}.
     */
    @Configuration
    public Properties configuration() {
        final var properties = new Properties();
        properties.setProperty("test.bootable." + RedisTestBootableExtension.PORT_PROPERTY, "0");
        properties.setProperty(RedisTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        properties.setProperty("test.bootable.it.marker", PROBE);
        return properties;
    }

    @Test
    @Order(1)
    void cdiExtensionOfTheDeploymentStartedTheRedisExtension() {
        assertNotNull(redis, "the deployment has no RedisTestBootableExtension bean to inject");
        assertTrue(redis.isStarted(), "the CDI extension did not start the Redis extension of the deployment");
        assertEquals(1, redis.getStartCount(), "the deployment started the Redis extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(RedisTestBootableExtension.class, redis.getClass(),
                "the injected Redis extension is not a container-managed bean: " + redis.getClass().getName());
        assertTrue(redis.getListenPort() > 0,
                "the server of the deployment listens on no port: " + redis.connectionString());
        assertEquals("redis://" + RedisTestBootableExtension.LISTEN_ADDRESS + ':' + redis.getListenPort(),
                redis.connectionString(), "unexpected connection URL of the deployment");
    }

    @Test
    @Order(2)
    void deploymentStoresDataInTheServerOfTheDeployment() {
        // A client of the endpoint the extension reports: what a deployment's own code does with the embedded
        // server - store its keys, read them back over the Redis protocol.
        try (final var jedis = new Jedis(RedisTestBootableExtension.LISTEN_ADDRESS, redis.getListenPort())) {
            assertEquals(0, jedis.dbSize(), "the server of the deployment starts with data");
            jedis.set("book:978-3:isbn", "978-3");
            jedis.hset("book:978-3", "title", "Bootable in Action");
            assertEquals(2, jedis.dbSize(), "the deployment did not store its keys");
            assertEquals("978-3", jedis.get("book:978-3:isbn"),
                    "the server of the deployment answered another value than the deployment stored");
        }
    }

    @Test
    @Order(3)
    void secondClientSeesWhatTheDeploymentStored() {
        // The data of the deployment is server state, not client state: a second client of the same endpoint reads
        // what the first one stored.
        try (final var jedis = new Jedis(RedisTestBootableExtension.LISTEN_ADDRESS, redis.getListenPort())) {
            assertEquals(2, jedis.dbSize(), "a second client of the server does not see the data of the deployment");
        }
    }

    @Test
    @Order(4)
    void deploymentConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = RedisTestBootableExtension.START_MARKER + " " + RedisTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("connectionString=" + redis.connectionString()),
                "the start marker has no connection URL of the running server: " + markers);
        assertTrue(markers.contains("port=" + redis.getListenPort()),
                "the start marker has no port of the running server: " + markers);
    }

    private static void deleteMarkerFile() {
        try {
            Files.deleteIfExists(MARKER_FILE);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete the marker file " + MARKER_FILE, ex);
        }
    }
}
