package io.github.ralfbattenfeld.test.bootable.library.mongo;

import static com.mongodb.client.model.Filters.eq;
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
import org.bson.Document;
import com.mongodb.ConnectionString;
import com.mongodb.MongoTimeoutException;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.DisabledIf;

/**
 * Asserts what {@link MongoTestBootableExtension} does with its two lifecycle calls, in this JVM: the MongoDB server it
 * starts is a library server, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One
 * extension instance is shared by the methods, in the order below, because they assert on a sequence: the start, the
 * endpoint it opens, the data round trip through a real client of the connection string, a repeated start that must not
 * disturb the running server, the stop that stops mongod and closes the port again, and the markers the two calls left
 * in the marker file - the same channel the integration tests of the CDI module read, for the same reason (the log of a
 * stopped server is gone with it).
 * <p>
 * The data assertions go through {@link MongoClients}, not through anything of this module: the point of the module is
 * that a deployment gets a real MongoDB server on a real port, so the test talks to it the way a deployment does -
 * insert a document, find it again over the connection string the extension reports.
 * <p>
 * The port is configured as {@value MongoTestBootableExtension#DEFAULT_PORT}, so the extension picks a free one and
 * this test cannot collide with a port another module of the build uses. The first start downloads the mongod binary of
 * the default version into the local flapdoodle cache; later starts - and later builds - use the cache.
 * <p>
 * The whole class is disabled when the machine cannot run a mongod at all - the probe of {@link MongoAvailability}, the
 * same pattern the kafka-toxiproxy ITs use for their external server: the start of a test would fail on the environment
 * (the published mongod binaries need the OpenSSL 3 libraries) rather than on the extension, and the probe reports that
 * reason instead.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("MongoTestBootableExtension starts a MongoDB server and shuts it down again")
@DisabledIf(value = "io.github.ralfbattenfeld.test.bootable.library.mongo.MongoAvailability#mongodUnavailable", disabledReason = "mongod cannot run on this machine - the published mongod binaries of MongoDB 6+ need the "
        + "OpenSSL 3 libraries libssl.so.3 / libcrypto.so.3; see the MongoAvailability warning in the log")
class MongoTestBootableExtensionTest {

    private static final MongoTestBootableExtension EXTENSION = new MongoTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "mongo-library-markers.txt");

    @BeforeAll
    static void deleteMarkerFile() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer here, and the file is read after stop().
        Files.deleteIfExists(MARKER_FILE);
    }

    @Test
    @Order(1)
    @DisplayName("start() launches the MongoDB server and reports the endpoint in effect")
    void startLaunchesTheMongoDbServer() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the server does not report a port: " + EXTENSION.connectionString() + " configured "
                        + MongoTestBootableExtension.PORT_PROPERTY + '=' + MongoTestBootableExtension.DEFAULT_PORT);
        assertEquals("mongodb://" + MongoTestBootableExtension.LISTEN_ADDRESS + ':' + EXTENSION.getListenPort(),
                EXTENSION.connectionString(), "unexpected connection string of the server");
        assertSocketAccepts(EXTENSION.getListenPort());
    }

    @Test
    @Order(2)
    @DisplayName("a client of the connection string stores and reads data")
    void dataRoundTripsThroughARealClient() {
        try (var client = MongoClients.create(EXTENSION.connectionString())) {
            final var books = client.getDatabase("library").getCollection("books");
            assertEquals(0, books.countDocuments(), "the server of the extension starts with data");
            books.insertOne(new Document("title", "Bootable in Action").append("isbn", "978-3"));
            books.insertOne(new Document("title", "Weld in Action").append("isbn", "978-4"));
            assertEquals(2, books.countDocuments(), "the server did not store both documents");
            assertEquals("978-3", books.find(eq("title", "Bootable in Action")).first().getString("isbn"),
                    "the server answered another document than the one it was given");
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
        try (var client = MongoClients.create(EXTENSION.connectionString())) {
            assertEquals(2, client.getDatabase("library").getCollection("books").countDocuments(),
                    "the repeated start() dropped the data of the running server");
        }
    }

    @Test
    @Order(4)
    @DisplayName("stop() stops mongod and closes the listen port")
    void stopClosesTheListenPort() {
        final var connectionString = EXTENSION.connectionString();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertSocketRefused(EXTENSION.getListenPort());
        assertThrows(MongoTimeoutException.class, () -> {
            // The driver selects a server before it answers anything: against a closed port the selection times out.
            // The selection timeout is short, as a connection string option, so the test does not wait out the
            // 30 s default of the driver.
            try (var client = MongoClients
                    .create(new ConnectionString(connectionString + "/admin?serverSelectionTimeoutMS=2000"))) {
                client.getDatabase("library").getCollection("books").countDocuments();
            }
        }, () -> "the server is still answering the MongoDB protocol on " + connectionString);
        // the endpoint stays readable: the marker of the shutdown has to name the server that ran
        assertEquals(connectionString, EXTENSION.connectionString(),
                "stop() erased the endpoint report of the extension");
        assertNotEquals(MongoTestBootableExtension.NOT_STARTED, EXTENSION.connectionString(),
                "the stopped extension reports no endpoint");
    }

    @Test
    @Order(5)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        final var name = MongoTestBootableExtension.class.getName();
        assertTrue(markers.contains(MongoTestBootableExtension.START_MARKER + ' ' + name),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("connectionString=" + EXTENSION.connectionString()),
                () -> "the start marker does not report the endpoint: " + markers);
        assertTrue(markers.contains(MongoTestBootableExtension.STOP_MARKER + ' ' + name),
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
            socket.connect(new InetSocketAddress(MongoTestBootableExtension.LISTEN_ADDRESS, port), 10_000);
        } catch (IOException ex) {
            throw new AssertionError("nothing answers the MongoDB protocol on port " + port, ex);
        }
    }

    /** The TCP socket of a client is refused: the port of the stopped server is closed. */
    private static void assertSocketRefused(final int port) {
        try (final var socket = new Socket()) {
            socket.connect(new InetSocketAddress(MongoTestBootableExtension.LISTEN_ADDRESS, port), 5_000);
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
        properties.setProperty(MongoTestBootableExtension.PORT_PROPERTY,
                String.valueOf(MongoTestBootableExtension.DEFAULT_PORT));
        properties.setProperty(MongoTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }
}
