package io.github.ralfbattenfeld.test.bootable.extension.example.opentelemetrytracing;

import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import io.opentelemetry.proto.collector.logs.v1.LogsServiceGrpc;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceResponse;
import io.opentelemetry.proto.collector.metrics.v1.MetricsServiceGrpc;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceResponse;
import io.opentelemetry.proto.collector.trace.v1.TraceServiceGrpc;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * The OpenTelemetry collector of the quickstart as an in-process gRPC server: the quickstart ships its spans to a
 * Docker collector - the {@code otel/opentelemetry-collector} container of its docker-compose.yaml, listening on the
 * OTLP gRPC port 4317. This collector speaks the very same OTLP protocol, in the JVM of the integration test: the
 * opentelemetry subsystem of the bootable server exports its spans, metrics and logs to it exactly as it would to the
 * container, and the test reads the received spans back to assert what the quickstart's README tells a human reader to
 * look for in the collector's output.
 * <p>
 * The trace service records every span of every export - name and service name of the resource - into a list the test
 * polls; the metrics and the logs services accept what the subsystem exports besides the spans and drop them, so no
 * export fails with UNIMPLEMENTED. The server listens on the port the quickstart's CLI script hardcodes - the OTLP gRPC
 * port of the Docker collector - so the endpoint baked into the bootable JAR by the script (http://localhost:4317)
 * reaches it; the port must be free, exactly as the port of the Docker collector would be.
 */
final class InProcessOtlpCollector {

    /** The OTLP gRPC port of the quickstart: the one configure-opentelemetry.cli hardcodes for the endpoint. */
    static final int OTLP_PORT = 4317;

    /** A span the collector received: its name and the service.name attribute of its resource, when exported. */
    record ReceivedSpan(String name, String serviceName) {
    }

    private final List<ReceivedSpan> receivedSpans = Collections.synchronizedList(new ArrayList<>());

    private Server server;

    /**
     * Starts the collector on the OTLP port of the quickstart.
     *
     * @throws IOException
     *             if the gRPC server cannot bind the port - a collector already running on it, the Docker one of the
     *             quickstart, blocks the start
     */
    void start() throws IOException {
        server = ServerBuilder.forPort(OTLP_PORT) //
                .addService(new RecordingTraceService()) //
                .addService(new IgnoringMetricsService()) //
                .addService(new IgnoringLogsService()) //
                .build() //
                .start();
    }

    /** The port the collector listens on; the endpoint of the subsystem points at it. */
    int getPort() {
        return server.getPort();
    }

    /** Shuts the collector down; a collector that is already stopped stays stopped. */
    void stop() {
        if (server != null) {
            server.shutdownNow();
            server = null;
        }
    }

    /** The spans received so far, in the order the exports carried them; a copy, safe to iterate. */
    List<ReceivedSpan> getReceivedSpans() {
        synchronized (receivedSpans) {
            return List.copyOf(receivedSpans);
        }
    }

    /**
     * Polls the received spans until at least {@code count} of them match the predicate, and fails with the spans
     * received so far when the timeout passes without a match. The exports of the subsystem are batched, so a span
     * reaches the collector seconds after the request that recorded it.
     */
    void awaitMatchingSpans(final int count, final Predicate<ReceivedSpan> matcher, final Duration timeout)
            throws InterruptedException {
        final var deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (getReceivedSpans().stream().filter(matcher).count() >= count) {
                return;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("the collector did not receive " + count + " matching spans within "
                + timeout.toSeconds() + " s; received so far: " + getReceivedSpans());
    }

    /**
     * The trace service of the OTLP protocol: records every span of every export and acknowledges the export with the
     * empty response, the way a collector that accepts everything does.
     */
    private final class RecordingTraceService extends TraceServiceGrpc.TraceServiceImplBase {

        @Override
        public void export(final ExportTraceServiceRequest request,
                final StreamObserver<ExportTraceServiceResponse> responseObserver) {
            for (final ResourceSpans resourceSpans : request.getResourceSpansList()) {
                final var serviceName = serviceNameOf(resourceSpans.getResource().getAttributesList());
                for (final ScopeSpans scopeSpans : resourceSpans.getScopeSpansList()) {
                    for (final Span span : scopeSpans.getSpansList()) {
                        receivedSpans.add(new ReceivedSpan(span.getName(), serviceName));
                    }
                }
            }
            responseObserver.onNext(ExportTraceServiceResponse.getDefaultInstance());
            responseObserver.onCompleted();
        }
    }

    /**
     * The metrics and the logs service of the OTLP protocol: accept the runtime metrics and the log records the
     * subsystem exports besides the spans and drop them - this example asserts traces only, but an export the collector
     * refused would surface as an error of the exporter in the server log.
     */
    private static final class IgnoringMetricsService extends MetricsServiceGrpc.MetricsServiceImplBase {

        @Override
        public void export(final ExportMetricsServiceRequest request,
                final StreamObserver<ExportMetricsServiceResponse> responseObserver) {
            responseObserver.onNext(ExportMetricsServiceResponse.getDefaultInstance());
            responseObserver.onCompleted();
        }
    }

    /** The logs service; see {@link IgnoringMetricsService}. */
    private static final class IgnoringLogsService extends LogsServiceGrpc.LogsServiceImplBase {

        @Override
        public void export(final ExportLogsServiceRequest request,
                final StreamObserver<ExportLogsServiceResponse> responseObserver) {
            responseObserver.onNext(ExportLogsServiceResponse.getDefaultInstance());
            responseObserver.onCompleted();
        }
    }

    /** The service.name attribute of a resource, or null when the export carried none. */
    private static String serviceNameOf(final List<KeyValue> attributes) {
        for (final KeyValue attribute : attributes) {
            if ("service.name".equals(attribute.getKey())) {
                final AnyValue value = attribute.getValue();
                if (value.getValueCase() == AnyValue.ValueCase.STRING_VALUE) {
                    return value.getStringValue();
                }
            }
        }
        return null;
    }
}
