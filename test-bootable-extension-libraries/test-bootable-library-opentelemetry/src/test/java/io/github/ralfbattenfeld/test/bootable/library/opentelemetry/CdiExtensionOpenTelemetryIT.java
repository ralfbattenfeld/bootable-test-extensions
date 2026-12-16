package io.github.ralfbattenfeld.test.bootable.library.opentelemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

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

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The telemetry pipeline of this module, running as a bean of a real Jakarta EE deployment: the TomEE
 * {@link RunWithApplicationComposer ApplicationComposer} of JUnit 5 boots a container in the test JVM and composes an
 * application out of {@link OpenTelemetryTestBootableExtension}, with {@link TestBootableCdiExtension} of the CDI
 * module registered as a portable CDI extension of that application.
 * <p>
 * Nothing in this test calls {@link OpenTelemetryTestBootableExtension#start(Properties)}: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the deployment and starts
 * them, so by the first test line of this class the deployment already runs the in-memory pipeline - installed as the
 * global OpenTelemetry, with the configuration this test passed as {@link #configuration()}. The test then injects the
 * bean of the deployment and records a span through the global entry point the deployment code uses: the span is
 * exported into the memory of the pipeline and read back from the bean, with the configured service name in its
 * resource.
 * <p>
 * This is the same pair - the CDI extension and this library - that a bootable JAR runs, only without WildFly: the
 * composer boots the container in-process, which makes the pipeline, the recorded spans and the injected bean
 * observable from the test. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 * <p>
 * {@code @TestInstance(PER_CLASS)} belongs to {@link ExtensionMode#PER_ALL} here: the composer boots one container for
 * the class and injects the deployment bean into the test instance, so it needs one test instance for the whole class.
 * With the default per-method lifecycle it refuses to start ("No test instances available for the given extension
 * context"), and per-each mode would restart the container - and the pipeline - for every test method.
 */
@RunWithApplicationComposer(mode = ExtensionMode.PER_ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Classes(cdi = true, value = OpenTelemetryTestBootableExtension.class)
@CdiExtensions(TestBootableCdiExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// public, not package-private: the composer invokes the @Configuration method of the test class reflectively, from its
// own package, and reflection refuses to invoke a member of a class that is not accessible to it
public class CdiExtensionOpenTelemetryIT {

    /** The marker file of this run; see {@link OpenTelemetryTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "cdi-opentelemetry-markers.txt");

    /** The service name this run configures; the recorded spans must carry it in their resource. */
    private static final String SERVICE_NAME = "cdi-it-service";

    /** The instrumentation scope name of the tracer the test records through. */
    private static final String SCOPE = "cdi-opentelemetry-it";

    static {
        // The container boots in the beforeAll() of the composer extension, which runs BEFORE any @BeforeAll method of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the initialisation of the test class, which the JVM guarantees
        // to have finished before the first callback of the extension, and the marker file of this run is deleted here
        // for the same reason. configuration() passes the very same properties again as the composer configuration.
        System.setProperty("test.bootable." + OpenTelemetryTestBootableExtension.SERVICE_NAME_PROPERTY, SERVICE_NAME);
        System.setProperty(OpenTelemetryTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        deleteMarkerFile();
    }

    /**
     * The bean of the composed deployment, injected by the container: the same object the CDI extension started,
     * obtained the way a test in a deployment obtains it - which is what makes the span assertions below assertions
     * about the pipeline of a deployment, not about a pipeline this test constructed.
     */
    @Inject
    OpenTelemetryTestBootableExtension openTelemetry;

    /**
     * The configuration of the composed application. The composer publishes these properties as the JVM system
     * properties of the running container, which is exactly where {@link TestBootableCdiExtension} reads its extension
     * configuration from: the {@code test.bootable.} prefix is stripped there, so
     * {@code test.bootable.opentelemetry.service.name} arrives at the extension as {@code opentelemetry.service.name}.
     */
    @Configuration
    public Properties configuration() {
        final var properties = new Properties();
        properties.setProperty("test.bootable." + OpenTelemetryTestBootableExtension.SERVICE_NAME_PROPERTY,
                SERVICE_NAME);
        properties.setProperty(OpenTelemetryTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }

    private static void deleteMarkerFile() {
        try {
            Files.deleteIfExists(MARKER_FILE);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete " + MARKER_FILE + " before the deployment starts", ex);
        }
    }

    @Test
    @Order(1)
    void cdiExtensionOfTheDeploymentStartedThePipeline() {
        assertNotNull(openTelemetry, "the deployment has no OpenTelemetryTestBootableExtension bean to inject");
        assertTrue(openTelemetry.isStarted(), "the CDI extension did not start the pipeline of the deployment");
        assertEquals(1, openTelemetry.getStartCount(), "the deployment started the pipeline more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(OpenTelemetryTestBootableExtension.class, openTelemetry.getClass(),
                "the injected pipeline extension is not a container-managed bean: "
                        + openTelemetry.getClass().getName());
        assertTrue(openTelemetry.isGlobalOpenTelemetryInstalled(),
                "the pipeline of the deployment is not the global OpenTelemetry of the JVM");
        assertTrue(GlobalOpenTelemetry.isSet(), "the global OpenTelemetry is not set by the deployment");
    }

    @Test
    @Order(2)
    void deploymentSpanIsRecordedByThePipelineOfTheDeployment() {
        // The span is created through the global entry point - the way the code under test of a deployment creates it
        openTelemetry.resetSpans();
        GlobalOpenTelemetry.getTracer(SCOPE).spanBuilder("deployment-span").startSpan().end();
        assertEquals(1, openTelemetry.getSpanCount(),
                "the span of the deployment was not recorded by the pipeline of the deployment");
        final var span = openTelemetry.getFinishedSpans().get(0);
        assertEquals("deployment-span", span.getName(), "the pipeline of the deployment recorded another span");
        assertEquals(SERVICE_NAME, span.getResource().getAttributes().get(AttributeKey.stringKey("service.name")),
                "the recorded span does not carry the service name of the deployment configuration");
    }

    @Test
    @Order(3)
    void deploymentConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = OpenTelemetryTestBootableExtension.START_MARKER + " "
                + OpenTelemetryTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("serviceName=" + SERVICE_NAME),
                "the start marker has no service name of the pipeline: " + markers);
        assertTrue(markers.contains("global=true"),
                "the start marker does not report the global registration: " + markers);
    }
}
