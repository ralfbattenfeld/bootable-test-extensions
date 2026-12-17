package io.github.ralfbattenfeld.test.bootable.extension.example.opentelemetrytracing;

import static io.github.ralfbattenfeld.test.bootable.extension.example.opentelemetrytracing.OpenTelemetryTracingIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.opentelemetrytracing.OpenTelemetryTracingIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.opentelemetrytracing.OpenTelemetryTracingIT.MANAGEMENT_PORT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.WildFlyCli;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly quickstart opentelemetry-tracing as an integration test: the quickstart - a Jakarta REST application
 * whose endpoints are traced, the explicit ones with an injected {@code io.opentelemetry.api.trace.Tracer} - runs on
 * the bootable JAR this module builds, shipping its spans to an in-process collector this test starts in its own JVM,
 * with no Docker collector, no managed server and no manual CLI step in between.
 * <p>
 * The quickstart normally reaches its traced state by hand: the Docker collector container of its docker-compose.yaml
 * on the OTLP gRPC port 4317 and the configure-opentelemetry.cli script against a live server. This test replaces those
 * two manual steps one for one:
 * <ul>
 * <li><b>The collector</b> - {@link InProcessOtlpCollector} is a gRPC server speaking the OTLP protocol the
 * quickstart's container speaks, in the JVM of this test, on the very port the script hardcodes - 4317, the port that
 * must be free instead of the one the Docker container would occupy. The subsystem exports to it exactly as it would to
 * the container; the test reads the received spans back instead of a human reading the collector's output.</li>
 * <li><b>The server configuration</b> - the quickstart's configure-opentelemetry.cli, copied into this module
 * unchanged, is baked into the bootable JAR by the wildfly-maven-plugin in the package phase - the packaging-scripts
 * mechanism the quickstart itself uses, so the bootable JAR carries the exporter configuration (the endpoint
 * localhost:4317, the otlp exporter, the always-on sampler) from the first startup on; the endpoint attribute is not
 * hot-updatable on a running server, which is why the configuration belongs into the package phase rather than into a
 * CLI session of the test. The galleon layers of the bootable JAR (cdi, jaxrs, deployment-scanner, management,
 * opentelemetry) provision the parts of the script the server already carries: the extension and the subsystem, so the
 * guarded block of the script stays a no-op.</li>
 * <li><b>The deployment</b> - the unmodified quickstart WAR deploys through {@code cli.execute("deploy ...")}, the same
 * command the jboss-cli console runs; the command blocks until the deployment has started and the instrumentation of
 * its JAX-RS endpoints is in place.</li>
 * </ul>
 * The assertions are the ones of the quickstart's own ITs - the HTTP status of every endpoint - extended by what the
 * quickstart leaves to the collector: that the spans of both endpoints really arrive, the automatically traced one and
 * the two the bean records by hand. Named *IT so failsafe runs it in the integration-test phase, after the
 * wildfly-maven-plugin has produced the bootable JAR in the package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("opentelemetry-tracing quickstart on a bootable server with an in-process OTLP collector")
class OpenTelemetryTracingIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/opentelemetry-tracing-harness-bootable.jar";
    static final String INSTALL_DIR = "target/bootable-install";
    static final int MANAGEMENT_PORT = 9990;

    /** The quickstart WAR the before-all deploys; built by the sibling module of the aggregator. */
    private static final String APP_WAR = "../opentelemetry-tracing/target/opentelemetry-tracing.war";

    /** The application of the quickstart, on the default HTTP port of the server. */
    private static final String APP_BASE_URL = "http://localhost:8080/opentelemetry-tracing";

    /** How long the subsystem may take to export a span: the exports are batched, not immediate. */
    private static final Duration SPAN_TIMEOUT = Duration.ofSeconds(30);

    /** The names of the two spans ExplicitlyTracedBean records through the injected Tracer. */
    private static final String PREPARE_HELLO_SPAN = "prepare-hello";
    private static final String PROCESS_HELLO_SPAN = "process-hello";

    /** The in-process collector of this test JVM - started before the deployment, stopped after the tests. */
    private static InProcessOtlpCollector collector;

    /**
     * Starts the collector in this JVM, verifies the exporter configuration the packaging script baked into the
     * bootable JAR, then deploys the quickstart. The before-all opens its own CLI session - the injected
     * {@link WildFlyCli} parameters belong to the test methods - and closes it with the block; every operation fails
     * the class through a WildFlyCliException if the server rejects it, so a broken configuration never reaches a test.
     */
    @BeforeAll
    static void startCollectorThenDeploy() throws IOException, InterruptedException {
        collector = new InProcessOtlpCollector();
        collector.start();
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT)) {
            // The configuration configure-opentelemetry.cli baked into the bootable JAR: the OTLP exporter sends
            // to the collector of this test - the same host the script's ${OTEL_COLLECTOR_HOST:localhost} resolves
            // to, the port the collector listens on. The attribute is not hot-updatable on a running server, and
            // the script leaves it as the expression it wrote; the server resolves the expression per request, so
            // the read resolves it too - what it returns is what the exporter targets. The read is polled: right
            // after the startup the CLI occasionally receives the unresolved expression, the next read resolves
            // it; the polling absorbs that, the assertion itself stays exact.
            final var expectedEndpoint = "http://localhost:" + InProcessOtlpCollector.OTLP_PORT;
            final var deadline = System.nanoTime() + SPAN_TIMEOUT.toNanos();
            String endpoint = "";
            while (!endpoint.contains(expectedEndpoint)) {
                endpoint = cli
                        .execute("/subsystem=opentelemetry:read-attribute(name=endpoint,resolve-expressions=true)");
                if (!endpoint.contains(expectedEndpoint) && System.nanoTime() >= deadline) {
                    break;
                }
                Thread.sleep(500);
            }
            final var resolvedEndpoint = endpoint;
            assertTrue(resolvedEndpoint.contains(expectedEndpoint),
                    () -> "the opentelemetry subsystem does not export to the collector: " + resolvedEndpoint);
            // The quickstart WAR deploys last, so its instrumentation is in place before the first request;
            // 'deploy' blocks until the deployment has started.
            cli.execute("deploy " + APP_WAR);
        }
    }

    /** Stops the collector of this JVM again; the server is stopped by the extension after the tests. */
    @AfterAll
    static void stopCollector() {
        if (collector != null) {
            collector.stop();
            collector = null;
        }
    }

    @Test
    @Order(1)
    @DisplayName("the root endpoint answers, as the quickstart's own IT checks")
    void rootEndpointIsAvailable() throws Exception {
        final var body = get("");
        assertTrue(body.contains("deployed successfully"), () -> "unexpected servlet response: " + body);
    }

    @Test
    @Order(2)
    @DisplayName("the implicit-trace endpoint answers and the server exports the span of the request")
    void implicitTraceIsExported() throws Exception {
        // The span of a request is recorded by the instrumentation of the server, not by the application: the test
        // counts the spans before the request and waits for the export that carries at least one more.
        final var spansBefore = collector.getReceivedSpans().size();
        final var body = get("/implicit-trace");
        assertEquals("hello", body);
        collector.awaitMatchingSpans(spansBefore + 1, span -> true, SPAN_TIMEOUT);
    }

    @Test
    @Order(3)
    @DisplayName("the explicit-trace endpoint answers and both spans of the bean reach the collector")
    void explicitTraceIsExported() throws Exception {
        final var body = get("/explicit-trace");
        assertEquals("HELLO", body);
        // The two spans ExplicitlyTracedBean records through the injected Tracer - named by the application, so
        // the assertion names them too, the way a reader of the quickstart's collector output would look for them.
        collector.awaitMatchingSpans(1, span -> PREPARE_HELLO_SPAN.equals(span.name()), SPAN_TIMEOUT);
        collector.awaitMatchingSpans(1, span -> PROCESS_HELLO_SPAN.equals(span.name()), SPAN_TIMEOUT);
    }

    @Test
    @Order(4)
    @DisplayName("the deployed quickstart WAR shows up in the management model of the running server")
    void deployedWarIsVisible(WildFlyCli cli) {
        // The injected CLI of the test method: the deployment the before-all made is part of the server model.
        assertTrue(cli.execute("ls /deployment").contains("opentelemetry-tracing.war"));
    }

    /** The GET of an endpoint of the quickstart, with the status check of the quickstart's own tests. */
    private static String get(final String path) throws IOException, InterruptedException {
        try (final var client = HttpClient.newHttpClient()) {
            final var response = client.send(HttpRequest.newBuilder(URI.create(APP_BASE_URL + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), () -> "GET " + path + " responded with " + response.statusCode());
            return response.body();
        }
    }
}
