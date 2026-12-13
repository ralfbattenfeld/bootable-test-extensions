package io.github.ralfbattenfeld.test.bootable.library.mongo;

import static com.mongodb.client.model.Filters.eq;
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
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.extension.ExtendWith;

import org.jboss.weld.junit.jupiter.WeldInitiator;
import org.jboss.weld.junit.jupiter.WeldJunit5Extension;
import org.jboss.weld.junit.jupiter.WeldSetup;

import org.bson.Document;
import com.mongodb.client.MongoClients;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The Weld twin of {@link CdiExtensionMongoIT}: the same MongoDB library and the same {@link TestBootableCdiExtension}
 * portable extension, but in a Weld SE container instead of a TomEE OpenEJB one. {@link WeldJunit5Extension} boots the
 * Weld container in the test JVM - once for the whole class, {@link TestInstance.Lifecycle#PER_CLASS} - from
 * {@link #weld}, which registers {@link TestBootableCdiExtension} as the container's portable extension (the Weld
 * counterpart of the composer's {@code @CdiExtensions}) and {@link MongoTestBootableExtension} as the bean of the
 * container. The explicit registration is not optional: the {@link WeldInitiator} of {@link WeldJunit5Extension}
 * disables automatic discovery, and with it the service-loader pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link MongoTestBootableExtension#start(java.util.Properties)} either: the CDI extension
 * observes {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the container and
 * starts them, so by the first test line of this class the container has already started the MongoDB server - with the
 * configuration this test passed as JVM system properties in its static initializer, which is exactly where
 * {@link TestBootableCdiExtension#configuration()} reads from. The test then injects the bean of the container and
 * stores and reads data over the connection string the extension reports, exactly like the OpenEJB twin does.
 * <p>
 * The point of the class is the container: the openejb-junit IT proves the extension works in TomEE OpenEJB, this one
 * proves the very same pair works in Weld (weld-junit-jupiter 6, Weld SE), so the modules are not welded to a single
 * CDI implementation. Run it with {@code mvn verify} (it is an IT, the container boot and the mongod start cost a few
 * seconds).
 * <p>
 * The whole class is disabled when the machine cannot run a mongod at all - the probe of {@link MongoAvailability},
 * evaluated before the Weld container boots: the CDI extension would record a start failure of the environment rather
 * than of the extension, and the probe reports that reason instead.
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisabledIf(value = "io.github.ralfbattenfeld.test.bootable.library.mongo.MongoAvailability#mongodUnavailable", disabledReason = "mongod cannot run on this machine - the published mongod binaries of MongoDB 6+ need the "
        + "OpenSSL 3 libraries libssl.so.3 / libcrypto.so.3; see the MongoAvailability warning in the log")
class WeldCdiExtensionMongoIT {

    /** The Weld container of the class: the CDI portable extension and the MongoDB extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, MongoTestBootableExtension.class).build();

    /** The marker file of this run; see {@link MongoTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-mongo-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "weld-cdi-mongo-it";

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the static initializer of the test class, and the marker file
        // of this run is deleted here for the same reason.
        System.setProperty("test.bootable." + MongoTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty(MongoTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        deleteMarkerFile();
    }

    /**
     * The bean of the Weld container, injected by the extension: the same object the CDI extension started, obtained
     * the way a test in a deployment obtains it - which is what makes the data assertions below assertions about the
     * MongoDB server of a container, not about a server this test constructed.
     */
    @Inject
    MongoTestBootableExtension mongo;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheMongoExtension() {
        assertNotNull(mongo, "the container has no MongoTestBootableExtension bean to inject");
        assertTrue(mongo.isStarted(), "the CDI extension did not start the MongoDB extension of the container");
        assertEquals(1, mongo.getStartCount(), "the container started the MongoDB extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(MongoTestBootableExtension.class, mongo.getClass(),
                "the injected MongoDB extension is not a container-managed bean: " + mongo.getClass().getName());
        assertTrue(mongo.getListenPort() > 0,
                "the server of the container listens on no port: " + mongo.connectionString());
        assertEquals("mongodb://" + MongoTestBootableExtension.LISTEN_ADDRESS + ':' + mongo.getListenPort(),
                mongo.connectionString(), "unexpected connection string of the container");
    }

    @Test
    @Order(2)
    void containerStoresDataInTheServerOfTheContainer() {
        // A client of the connection string the extension reports: what a deployment's own code does with the
        // embedded server - store its documents, read them back over the wire protocol.
        try (var client = MongoClients.create(mongo.connectionString())) {
            final var books = client.getDatabase("inventory").getCollection("books");
            assertEquals(0, books.countDocuments(), "the server of the container starts with data");
            books.insertOne(new Document("title", "Bootable in Action").append("isbn", "978-3"));
            assertEquals(1, books.countDocuments(), "the container did not store its document");
            assertEquals("978-3", books.find(eq("title", "Bootable in Action")).first().getString("isbn"),
                    "the server of the container answered another document than the container stored");
        }
    }

    @Test
    @Order(3)
    void secondClientSeesWhatTheContainerStored() {
        // The data of the container is server state, not client state: a second client of the same connection
        // string reads what the first one stored.
        try (var client = MongoClients.create(mongo.connectionString())) {
            assertEquals(1, client.getDatabase("inventory").getCollection("books").countDocuments(),
                    "a second client of the server does not see the data of the container");
        }
    }

    @Test
    @Order(4)
    void containerConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = MongoTestBootableExtension.START_MARKER + " " + MongoTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("connectionString=" + mongo.connectionString()),
                "the start marker has no connection string of the running server: " + markers);
        assertTrue(markers.contains("port=" + mongo.getListenPort()),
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
