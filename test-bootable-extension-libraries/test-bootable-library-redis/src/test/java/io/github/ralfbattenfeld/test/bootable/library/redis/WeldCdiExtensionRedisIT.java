package io.github.ralfbattenfeld.test.bootable.library.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

import org.jboss.weld.junit.jupiter.WeldInitiator;
import org.jboss.weld.junit.jupiter.WeldJunit5Extension;
import org.jboss.weld.junit.jupiter.WeldSetup;

import redis.clients.jedis.Jedis;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The Weld twin of {@link CdiExtensionRedisIT}: the same Redis library and the same {@link TestBootableCdiExtension}
 * portable extension, but in a Weld SE container instead of a TomEE OpenEJB one. {@link WeldJunit5Extension} boots the
 * Weld container in the test JVM - once for the whole class, {@link TestInstance.Lifecycle#PER_CLASS} - from
 * {@link #weld}, which registers {@link TestBootableCdiExtension} as the container's portable extension (the Weld
 * counterpart of the composer's {@code @CdiExtensions}) and {@link RedisTestBootableExtension} as the bean of the
 * container. The explicit registration is not optional: the {@link WeldInitiator} of {@link WeldJunit5Extension}
 * disables automatic discovery, and with it the service-loader pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link RedisTestBootableExtension#start(java.util.Properties)} either: the CDI extension
 * observes {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the container and
 * starts them, so by the first test line of this class the container has already started the Redis server - with the
 * configuration this test passed as JVM system properties in its static initializer, which is exactly where
 * {@link TestBootableCdiExtension#configuration()} reads from. The test then injects the bean of the container and
 * stores and reads keys over the endpoint the extension reports, exactly like the OpenEJB twin does.
 * <p>
 * The point of the class is the container: the openejb-junit IT proves the extension works in TomEE OpenEJB, this one
 * proves the very same pair works in Weld (weld-junit-jupiter 6, Weld SE), so the modules are not welded to a single
 * CDI implementation. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeldCdiExtensionRedisIT {

    /** The Weld container of the class: the CDI portable extension and the Redis extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, RedisTestBootableExtension.class).build();

    /** The marker file of this run; see {@link RedisTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-redis-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "weld-cdi-redis-it";

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the static initializer of the test class, and the marker file
        // of this run is deleted here for the same reason.
        System.setProperty("test.bootable." + RedisTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty(RedisTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        deleteMarkerFile();
    }

    /**
     * The bean of the Weld container, injected by the extension: the same object the CDI extension started, obtained
     * the way a test in a deployment obtains it - which is what makes the data assertions below assertions about the
     * Redis server of a container, not about a server this test constructed.
     */
    @Inject
    RedisTestBootableExtension redis;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheRedisExtension() {
        assertNotNull(redis, "the container has no RedisTestBootableExtension bean to inject");
        assertTrue(redis.isStarted(), "the CDI extension did not start the Redis extension of the container");
        assertEquals(1, redis.getStartCount(), "the container started the Redis extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(RedisTestBootableExtension.class, redis.getClass(),
                "the injected Redis extension is not a container-managed bean: " + redis.getClass().getName());
        assertTrue(redis.getListenPort() > 0,
                "the server of the container listens on no port: " + redis.connectionString());
        assertEquals("redis://" + RedisTestBootableExtension.LISTEN_ADDRESS + ':' + redis.getListenPort(),
                redis.connectionString(), "unexpected connection URL of the container");
    }

    @Test
    @Order(2)
    void containerStoresDataInTheServerOfTheContainer() {
        // A client of the endpoint the extension reports: what a deployment's own code does with the embedded
        // server - store its keys, read them back over the Redis protocol.
        try (final var jedis = new Jedis(RedisTestBootableExtension.LISTEN_ADDRESS, redis.getListenPort())) {
            assertEquals(0, jedis.dbSize(), "the server of the container starts with data");
            jedis.set("book:978-3:isbn", "978-3");
            jedis.hset("book:978-3", "title", "Bootable in Action");
            assertEquals(2, jedis.dbSize(), "the container did not store its keys");
            assertEquals("978-3", jedis.get("book:978-3:isbn"),
                    "the server of the container answered another value than the container stored");
        }
    }

    @Test
    @Order(3)
    void secondClientSeesWhatTheContainerStored() {
        // The data of the container is server state, not client state: a second client of the same endpoint reads
        // what the first one stored.
        try (final var jedis = new Jedis(RedisTestBootableExtension.LISTEN_ADDRESS, redis.getListenPort())) {
            assertEquals(2, jedis.dbSize(), "a second client of the server does not see the data of the container");
        }
    }

    @Test
    @Order(4)
    void containerConfigurationReachedTheExtension() throws IOException {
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
