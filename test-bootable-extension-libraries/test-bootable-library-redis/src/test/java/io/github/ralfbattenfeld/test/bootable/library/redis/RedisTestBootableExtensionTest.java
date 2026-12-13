package io.github.ralfbattenfeld.test.bootable.library.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisConnectionException;

/**
 * Asserts what {@link RedisTestBootableExtension} does with its two lifecycle calls, in this JVM: the Redis server it
 * starts is a library server, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One
 * extension instance is shared by the methods, in the order below, because they assert on a sequence: the start, the
 * endpoint it opens, the data round trip through a real Jedis client of the endpoint, a repeated start that must not
 * disturb the running server, the stop that closes the port again, and the markers the two calls left in the marker
 * file - the same channel the integration tests of the CDI module read, for the same reason (the log of a stopped
 * server is gone with it).
 * <p>
 * The data assertions go through {@link Jedis}, not through anything of this module: the point of the module is that a
 * deployment gets a real Redis server on a real port, so the test talks to it the way a deployment does - store a key,
 * read it back over the Redis protocol the server implements.
 * <p>
 * The port is configured as {@value RedisTestBootableExtension#DEFAULT_PORT}, so the server picks a free one and this
 * test cannot collide with a port another module of the build uses.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("RedisTestBootableExtension starts a Redis server and shuts it down again")
class RedisTestBootableExtensionTest {

    private static final RedisTestBootableExtension EXTENSION = new RedisTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "redis-library-markers.txt");

    @BeforeAll
    static void deleteMarkerFile() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer here, and the file is read after stop().
        Files.deleteIfExists(MARKER_FILE);
    }

    @Test
    @Order(1)
    @DisplayName("start() launches the Redis server and reports the endpoint in effect")
    void startLaunchesTheRedisServer() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the server does not report a port: " + EXTENSION.connectionString() + " configured "
                        + RedisTestBootableExtension.PORT_PROPERTY + '=' + RedisTestBootableExtension.DEFAULT_PORT);
        assertEquals("redis://" + RedisTestBootableExtension.LISTEN_ADDRESS + ':' + EXTENSION.getListenPort(),
                EXTENSION.connectionString(), "unexpected connection URL of the server");
        assertSocketAccepts(EXTENSION.getListenPort());
    }

    @Test
    @Order(2)
    @DisplayName("a client of the endpoint stores and reads data")
    void dataRoundTripsThroughARealClient() {
        try (final var jedis = new Jedis(RedisTestBootableExtension.LISTEN_ADDRESS, EXTENSION.getListenPort())) {
            assertEquals("PONG", jedis.ping(), "the server of the extension does not answer the Redis protocol");
            assertEquals(0, jedis.dbSize(), "the server of the extension starts with data");
            jedis.set("book:978-3:isbn", "978-3");
            jedis.hset("book:978-3", "title", "Bootable in Action");
            assertEquals("978-3", jedis.get("book:978-3:isbn"),
                    "the server answered another value than the one it was given");
            assertEquals("Bootable in Action", jedis.hget("book:978-3", "title"),
                    "the server answered another hash field than the one it was given");
            assertEquals(2, jedis.dbSize(), "the server did not store both keys");
        }
    }

    @Test
    @Order(3)
    @DisplayName("a second start() keeps the single server and its data")
    void repeatedStartKeepsTheSingleServer() {
        final var port = EXTENSION.getListenPort();
        final var connectionString = EXTENSION.connectionString();
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "start() did not count the repeated call");
        assertEquals(port, EXTENSION.getListenPort(), "the repeated start() moved the listener off port " + port);
        assertEquals(connectionString, EXTENSION.connectionString(),
                "the repeated start() changed the endpoint of the running server");
        // the data of the first client survives the repeated start: it is the same server, not a fresh one
        try (final var jedis = new Jedis(RedisTestBootableExtension.LISTEN_ADDRESS, EXTENSION.getListenPort())) {
            assertEquals(2, jedis.dbSize(), "the repeated start() dropped the data of the running server");
        }
    }

    @Test
    @Order(4)
    @DisplayName("stop() closes the listen port")
    void stopClosesTheListenPort() {
        final var connectionString = EXTENSION.connectionString();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertSocketRefused(EXTENSION.getListenPort());
        assertThrows(JedisConnectionException.class, () -> {
            // The client opens a connection before it sends anything: against a closed port the connection is
            // refused, which the Jedis client wraps in its connection exception.
            try (final var jedis = new Jedis(RedisTestBootableExtension.LISTEN_ADDRESS, EXTENSION.getListenPort())) {
                jedis.ping();
            }
        }, () -> "the server is still answering the Redis protocol on " + connectionString);
        // the endpoint stays readable: the marker of the shutdown has to name the server that ran
        assertEquals(connectionString, EXTENSION.connectionString(),
                "stop() erased the endpoint report of the extension");
        assertNotEquals(RedisTestBootableExtension.NOT_STARTED, EXTENSION.connectionString(),
                "the stopped extension reports no endpoint");
    }

    @Test
    @Order(5)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        final var name = RedisTestBootableExtension.class.getName();
        assertTrue(markers.contains(RedisTestBootableExtension.START_MARKER + ' ' + name),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("connectionString=" + EXTENSION.connectionString()),
                () -> "the start marker does not report the endpoint: " + markers);
        assertTrue(markers.contains(RedisTestBootableExtension.STOP_MARKER + ' ' + name),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
    }

    @AfterAll
    static void ensureServerIsShutDown() {
        // Idempotent: a second stop() only reports that no server was running.
        EXTENSION.stop();
    }

    /** The TCP socket of a client really connects to the port the server reports. */
    private static void assertSocketAccepts(final int port) {
        try (final var socket = new Socket()) {
            socket.connect(new InetSocketAddress(RedisTestBootableExtension.LISTEN_ADDRESS, port), 10_000);
        } catch (IOException ex) {
            throw new AssertionError("nothing answers the Redis protocol on port " + port, ex);
        }
    }

    /** The TCP socket of a client is refused: the port of the stopped server is closed. */
    private static void assertSocketRefused(final int port) {
        try (final var socket = new Socket()) {
            socket.connect(new InetSocketAddress(RedisTestBootableExtension.LISTEN_ADDRESS, port), 5_000);
            throw new AssertionError("something still answers on port " + port + " after stop()");
        } catch (IOException ex) {
            // ConnectException (and, on some stacks, a SocketTimeoutException): the port is closed, as it should be.
        }
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: a free port, the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(RedisTestBootableExtension.PORT_PROPERTY,
                String.valueOf(RedisTestBootableExtension.DEFAULT_PORT));
        properties.setProperty(RedisTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }
}
