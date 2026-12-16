package io.github.ralfbattenfeld.test.bootable.library.opentelemetry;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asserts what {@link OpenTelemetryTestBootableExtension} does with its two lifecycle calls, in this JVM: the telemetry
 * pipeline is an in-memory SDK, so no bootable JAR is needed to exercise it and the test runs in the surefire phase.
 * One extension instance is shared by the methods, in the order below, because they assert on a sequence: the
 * never-started reports, the start that installs the pipeline as the global OpenTelemetry and records the span the test
 * creates through it, the repeated start that must not disturb the run, the reset that empties the recorded spans, the
 * stop that unregisters the pipeline and keeps the recorded spans readable, the start after the stop that installs a
 * new pipeline, and the markers the calls left in the marker file - the same channel the integration tests of the CDI
 * module read, for the same reason (the log of a stopped server is gone with it).
 * <p>
 * Every span assertion goes through {@link GlobalOpenTelemetry}, the entry point the deployment code uses, not through
 * the SDK of the extension directly: the point of the module is that the pipeline a deployment records through is the
 * pipeline this extension installed, so the test creates a span the way the code under test does.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("OpenTelemetryTestBootableExtension runs an in-memory telemetry pipeline for the deployment")
class OpenTelemetryTestBootableExtensionTest {

    private static final OpenTelemetryTestBootableExtension EXTENSION = new OpenTelemetryTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "opentelemetry-library-markers.txt");

    /** The service name this test configures; the recorded spans must carry it in their resource. */
    private static final String SERVICE_NAME = "otel-library-test";

    /** The instrumentation scope name of the tracer the test records through. */
    private static final String SCOPE = "opentelemetry-library-test";

    @BeforeAll
    static void deleteMarkerFile() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer here, and the file is read after stop().
        Files.deleteIfExists(MARKER_FILE);
    }

    @AfterAll
    static void stopThePipeline() {
        // The JVM of this test class must not leak a registered global OpenTelemetry into another test class of the
        // same fork; a repeated stop() is a no-op, so calling it here is safe whatever the ordered tests left behind.
        EXTENSION.stop();
    }

    @Test
    @Order(1)
    @DisplayName("an extension that never started hands out nothing")
    void neverStartedReportsNoPipeline() {
        final var neverStarted = new OpenTelemetryTestBootableExtension();
        assertFalse(neverStarted.isStarted(), "an extension that never started is started");
        assertFalse(neverStarted.isGlobalOpenTelemetryInstalled(),
                "an extension that never started installed a global");
        assertThrows(IllegalStateException.class, neverStarted::openTelemetrySdk,
                "an extension that never started hands out an SDK");
        assertThrows(IllegalStateException.class, neverStarted::inMemorySpanExporter,
                "an extension that never started hands out an exporter");
        assertThrows(IllegalStateException.class, neverStarted::getFinishedSpans,
                "an extension that never started hands out recorded spans");
        assertThrows(IllegalStateException.class, neverStarted::resetSpans,
                "an extension that never started resets spans");
    }

    @Test
    @Order(2)
    @DisplayName("start() installs the pipeline as the global OpenTelemetry and records the spans of it")
    void startInstallsThePipelineAndRecordsSpans() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.isGlobalOpenTelemetryInstalled(),
                "start() did not install the pipeline as the global OpenTelemetry of this JVM");
        assertTrue(GlobalOpenTelemetry.isSet(), "the global OpenTelemetry is not set after start()");

        // The span is created through the global entry point - the way the code under test of a deployment creates it
        GlobalOpenTelemetry.getTracer(SCOPE).spanBuilder("deployment-span").startSpan().end();
        assertEquals(1, EXTENSION.getSpanCount(), "the span of the deployment was not recorded by the pipeline");
        final var span = EXTENSION.getFinishedSpans().get(0);
        assertEquals("deployment-span", span.getName(), "the pipeline recorded another span");
        assertEquals(SERVICE_NAME, span.getResource().getAttributes().get(AttributeKey.stringKey("service.name")),
                "the recorded span does not carry the configured service name");

        // The repeated start reports and leaves the running pipeline alone: the recorded span survives it
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "the repeated start was not counted");
        assertEquals(1, EXTENSION.getSpanCount(), "the repeated start dropped the recorded spans");
    }

    @Test
    @Order(3)
    @DisplayName("resetSpans() empties the recorded spans between the phases of a test")
    void resetSpansEmptiesTheRecord() {
        EXTENSION.resetSpans();
        assertEquals(0, EXTENSION.getSpanCount(), "resetSpans() did not empty the recorded spans");
        GlobalOpenTelemetry.getTracer(SCOPE).spanBuilder("after-reset").startSpan().end();
        assertEquals(1, EXTENSION.getSpanCount(), "the pipeline does not record after resetSpans()");
        assertEquals("after-reset", EXTENSION.getFinishedSpans().get(0).getName(),
                "the pipeline recorded another span after the reset");
    }

    @Test
    @Order(4)
    @DisplayName("stop() unregisters the pipeline and keeps the recorded spans readable")
    void stopUnregistersAndKeepsTheSpansReadable() {
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertFalse(EXTENSION.isGlobalOpenTelemetryInstalled(), "stop() still reports an installed global");
        assertFalse(GlobalOpenTelemetry.isSet(), "stop() did not unregister the global OpenTelemetry");
        assertThrows(IllegalStateException.class, EXTENSION::openTelemetrySdk, "a stopped extension hands out an SDK");
        // The spans of the run are the report a test reads after the shutdown
        assertEquals(1, EXTENSION.getSpanCount(), "stop() dropped the recorded spans");
        // A repeated stop is a no-op that only reports
        EXTENSION.stop();
    }

    @Test
    @Order(5)
    @DisplayName("start() after stop() installs a new pipeline with empty recorded spans")
    void startAfterStopInstallsAgain() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() after stop() did not start the pipeline again");
        assertEquals(3, EXTENSION.getStartCount(), "start() after stop() was not counted");
        assertTrue(EXTENSION.isGlobalOpenTelemetryInstalled(),
                "start() after stop() did not install the new pipeline as the global OpenTelemetry");
        assertEquals(0, EXTENSION.getSpanCount(), "start() after stop() kept the spans of the previous run");
        GlobalOpenTelemetry.getTracer(SCOPE).spanBuilder("second-run").startSpan().end();
        assertEquals(1, EXTENSION.getSpanCount(), "the new pipeline does not record");
        // The SDK handed out is the running pipeline: a span recorded through it directly reaches the same exporter
        EXTENSION.openTelemetrySdk().getTracer(SCOPE).spanBuilder("through-the-sdk").startSpan().end();
        assertEquals(2, EXTENSION.getSpanCount(), "the SDK of the pipeline does not record into its exporter");
    }

    @Test
    @Order(6)
    @DisplayName("the markers report the configuration the pipeline ran with")
    void markersReportTheConfiguration() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = OpenTelemetryTestBootableExtension.START_MARKER + " "
                + OpenTelemetryTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("serviceName=" + SERVICE_NAME),
                "the start marker has no service name of the pipeline: " + markers);
        assertTrue(markers.contains("global=true"),
                "the start marker does not report the global registration: " + markers);
        assertTrue(markers.contains(OpenTelemetryTestBootableExtension.STOP_MARKER),
                "the marker file has no stop marker of the extension: " + markers);
    }

    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(OpenTelemetryTestBootableExtension.SERVICE_NAME_PROPERTY, SERVICE_NAME);
        properties.setProperty(OpenTelemetryTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }
}
