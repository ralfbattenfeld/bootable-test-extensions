package io.github.ralfbattenfeld.test.bootable.library.opentelemetry;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

import jakarta.enterprise.context.ApplicationScoped;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * OpenTelemetry testing SDK {@link ITestBootableExtension}: {@code start()} builds an in-memory telemetry pipeline - an
 * {@link SdkTracerProvider} exporting into an {@link InMemorySpanExporter}, wrapped in an {@link OpenTelemetrySdk} -
 * and installs it as the global OpenTelemetry, and {@code stop()} takes the pipeline down again. A test of a bootable
 * JAR deployment therefore gets a telemetry sink whose lifetime is exactly the lifetime of the server it tests: every
 * span the deployment records - through {@link GlobalOpenTelemetry}, the entry point the deployment code uses - is
 * exported into memory, and the test reads the recorded spans back from this bean after the fact instead of standing up
 * an exporter, a collector or an assertion library of its own.
 * <p>
 * The pipeline is the one of the OpenTelemetry testing SDK ({@code io.opentelemetry:opentelemetry-sdk-testing}):
 * {@link InMemorySpanExporter} keeps the exported {@link SpanData} of every ended span in a list, so an assertion is a
 * read of the list - name, attributes, resource, status of a span - and not a query against a running collector. The
 * tracer provider exports with a {@link SimpleSpanProcessor}, which hands a span to the exporter when it ends, on the
 * thread that ended it: a test reads the spans right after the code under test ran, without waiting for a batch to
 * flush.
 * <p>
 * <b>The global registration happens once per JVM.</b> {@link GlobalOpenTelemetry#set(OpenTelemetrySdk)} accepts the
 * first SDK a JVM registers and refuses every later one, so a start that finds a global already registered keeps the
 * pipeline it built - reachable through {@link #openTelemetrySdk()} - and reports that it is not the global one;
 * {@link #isGlobalOpenTelemetryInstalled()} says which of the two happened. {@code stop()} re-registers nothing and
 * only unregisters the SDK when this extension installed it.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker is the report of the effective configuration (the start
 * marker carries the service name and whether the global registration happened), so a test asserts on the pipeline the
 * deployment ran with.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the
 * pipeline with {@code @BootableExtension(jvmArgs = "-Dtest.bootable.opentelemetry.service.name=checkout")}:
 * <ul>
 * <li>{@value #SERVICE_NAME_PROPERTY} - the {@code service.name} the spans carry in their resource,
 * {@value #DEFAULT_SERVICE_NAME} (the default) when unset - the name a trace backend shows the spans under,</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to; the path is resolved against the working
 * directory of the server JVM, the module base directory of the tests.</li>
 * </ul>
 * <p>
 * The recorded spans are readable through {@link #getFinishedSpans()} - and through {@link #inMemorySpanExporter()}
 * directly, for what this class has no helper for, while the pipeline runs. A run keeps its spans after {@code stop()}
 * as a snapshot - the shutdown of the SDK clears the exporter, and the spans of the run are the report a test reads
 * after the fact - until {@link #resetSpans()} or the next {@code start()} replaces them with an empty list.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down. Keep {@code LoggingTestBootableExtension} of
 * that module next to it to watch the CDI lifecycle itself.
 */
@ApplicationScoped
public class OpenTelemetryTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the service name and the global registration in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-OPENTELEMETRY-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-OPENTELEMETRY-STOPPED";

    /** The {@code service.name} of the spans; see {@link #start(Properties)}. */
    public static final String SERVICE_NAME_PROPERTY = "opentelemetry.service.name";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module: one
     * {@code jvmArgs} string configures both extensions, and the file then shows the whole start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** The service name when the configuration does not name one. */
    public static final String DEFAULT_SERVICE_NAME = "test-bootable-deployment";

    private static final Logger _LOGGER = Logger.getLogger(OpenTelemetryTestBootableExtension.class.getName());

    /** The running pipeline, {@code null} between {@code stop()} and the next {@link #start(Properties)}. */
    private volatile OpenTelemetrySdk _sdk;

    /**
     * The exporter the running pipeline exports into, {@code null} between {@link #stop()} and the next
     * {@link #start(Properties)}: the SDK shutdown clears what the exporter recorded, so {@code stop()} snapshots the
     * spans of the run into {@link #_lastRecordedSpans} before it closes the pipeline and drops the exporter with it.
     */
    private volatile InMemorySpanExporter _exporter;

    /**
     * The spans of the last run that recorded any, kept after {@link #stop()}: the shutdown of the SDK clears the
     * exporter, and the spans of the run are the report a test reads after the fact. {@code null} until the first
     * {@link #start(Properties)}; the running pipeline reads its spans from the live exporter instead.
     */
    private volatile List<SpanData> _lastRecordedSpans;

    private volatile boolean _started;

    /** {@link GlobalOpenTelemetry#set(OpenTelemetrySdk)} accepted this pipeline, so {@link #stop()} unregisters it. */
    private volatile boolean _globalInstalled;

    /**
     * The {@code Properties} of the {@link #start(Properties)} call that started the running pipeline: {@code stop()}
     * reads {@link #MARKER_FILE_PROPERTY} from them, because the configuration of the shutdown is the configuration
     * this pipeline was started with - the JVM system properties of a bootable JAR are not what configured it.
     */
    private volatile Properties _configuration = new Properties();

    /** How often {@link #start(Properties)} was called, however it went. */
    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    /**
     * Starts the pipeline: a pipeline that is already running is reported and left alone, so calling {@code start()}
     * twice does not drop the spans that are recorded. The pipeline is installed as the global OpenTelemetry when the
     * JVM has no global yet; when it already has one - another extension registered first, or a previous run of the
     * same JVM - the pipeline stays reachable through {@link #openTelemetrySdk()} and
     * {@link #isGlobalOpenTelemetryInstalled()} says so.
     *
     * @throws IllegalStateException
     *             when the pipeline cannot be built; the CDI extension records the failure as a start failure of this
     *             extension
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_started && _sdk != null) {
            write(properties,
                    START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " already running");
            return;
        }
        _configuration = properties;
        final var serviceName = stringProperty(properties, SERVICE_NAME_PROPERTY, DEFAULT_SERVICE_NAME);
        try {
            final var exporter = InMemorySpanExporter.create();
            final var resource = Resource.getDefault().toBuilder()
                    .put(AttributeKey.stringKey("service.name"), serviceName).build();
            final var tracerProvider = SdkTracerProvider.builder().setResource(resource)
                    // SimpleSpanProcessor, not BatchSpanProcessor: a span reaches the exporter when it ends, on the
                    // thread that ended it, so a test reads the recorded spans without waiting for a batch to flush.
                    .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
            final var sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).build();
            boolean globalInstalled = false;
            try {
                GlobalOpenTelemetry.set(sdk);
                globalInstalled = true;
            } catch (IllegalStateException ex) {
                // The JVM registers the global OpenTelemetry once; a second registration is refused. The pipeline
                // stays usable through openTelemetrySdk(), and the report of the start says it is not the global one.
                _LOGGER.log(Level.WARNING, START_MARKER + " " + getClass().getName()
                        + " cannot install the pipeline as the global OpenTelemetry, this JVM has one already; the"
                        + " pipeline is reachable through openTelemetrySdk() only", ex);
            }
            // The spans of the previous run do not survive the new pipeline: a test reads the report of the run that
            // just ran, not the one of a deployment that started before it.
            _lastRecordedSpans = List.of();
            _exporter = exporter;
            _sdk = sdk;
            _globalInstalled = globalInstalled;
            _started = true;
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " serviceName="
                    + serviceName + " global=" + globalInstalled);
        } catch (RuntimeException ex) {
            _started = false;
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot build the pipeline", ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED " + ex);
            throw new IllegalStateException("cannot start the OpenTelemetry test SDK", ex);
        }
    }

    /**
     * Stops the pipeline: unregisters it as the global OpenTelemetry when this extension installed it, then shuts the
     * SDK down - the tracer provider flushes and closes the exporter. The recorded spans stay readable until the next
     * {@link #start(Properties)}: they are the report of the run. Repeated calls, and a call that never started a
     * pipeline, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var sdk = _sdk;
        final var properties = _configuration;
        final var globalInstalled = _globalInstalled;
        _sdk = null;
        _started = false;
        _globalInstalled = false;
        if (sdk == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no OpenTelemetry SDK was running");
            return;
        }
        // The spans of the run are the report a test reads after the shutdown: snapshot them out of the exporter
        // before the SDK close clears it, and drop the exporter with the pipeline.
        _lastRecordedSpans = List.copyOf(inMemorySpanExporter().getFinishedSpanItems());
        _exporter = null;
        if (globalInstalled) {
            // Unregister what start() registered, so the next start() of this or another extension can install its
            // own pipeline; a test that runs afterwards sees the default global OpenTelemetry again.
            GlobalOpenTelemetry.resetForTest();
        }
        try {
            sdk.close();
        } catch (RuntimeException ex) {
            // The spans already recorded are what matters, and they survive the shutdown; a failure of the shutdown
            // is reported and the marker of the shutdown is still written.
            _LOGGER.log(Level.WARNING, STOP_MARKER + " " + getClass().getName() + " shutdown failed", ex);
        }
        write(properties, STOP_MARKER + " " + getClass().getName());
    }

    /**
     * The running pipeline - the SDK the deployment's {@code GlobalOpenTelemetry} delegates to while this extension is
     * started, for everything the span accessors of this class cannot do: the meters and logs of the pipeline, the
     * tracer provider, the propagators.
     *
     * @throws IllegalStateException
     *             when no pipeline is running; the spans a stopped pipeline recorded stay readable through
     *             {@link #getFinishedSpans()}
     */
    public OpenTelemetrySdk openTelemetrySdk() {
        final var sdk = _sdk;
        if (sdk == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no OpenTelemetry SDK running; start() it before using it");
        }
        return sdk;
    }

    /**
     * The exporter the pipeline exports into: the list of recorded {@link SpanData} beyond the accessors of this class
     * - the snapshot and reset in one call, the raw items. Reachable while the pipeline runs; after {@link #stop()} the
     * SDK has cleared it, and the spans of the run stay readable through {@link #getFinishedSpans()}.
     *
     * @throws IllegalStateException
     *             when no pipeline is running
     */
    public InMemorySpanExporter inMemorySpanExporter() {
        final var exporter = _exporter;
        if (exporter == null) {
            throw new IllegalStateException(getClass().getSimpleName()
                    + " has not started an OpenTelemetry pipeline yet; start() it before using it");
        }
        return exporter;
    }

    /**
     * The spans the pipeline has recorded since the last {@link #resetSpans()} or {@link #start(Properties)} - the
     * report a test asserts on: name, attributes, resource and status of every span the deployment ended. After
     * {@link #stop()} the snapshot of the last run is returned: the spans of the run survive their shutdown.
     */
    public List<SpanData> getFinishedSpans() {
        final var exporter = _exporter;
        if (exporter != null) {
            return exporter.getFinishedSpanItems();
        }
        final var last = _lastRecordedSpans;
        if (last == null) {
            throw new IllegalStateException(getClass().getSimpleName()
                    + " has not started an OpenTelemetry pipeline yet; start() it before using it");
        }
        return last;
    }

    /** How many spans the pipeline has recorded since the last {@link #resetSpans()} or {@link #start(Properties)}. */
    public int getSpanCount() {
        return getFinishedSpans().size();
    }

    /**
     * Empties the recorded spans, between the phases of a test: what the code under test records afterwards is all a
     * test sees. The snapshot of a stopped run is emptied too.
     */
    public void resetSpans() {
        // Reads through getFinishedSpans(), so an extension that never started still fails here
        getFinishedSpans();
        final var exporter = _exporter;
        if (exporter != null) {
            exporter.reset();
        }
        _lastRecordedSpans = List.of();
    }

    /** {@code true} between {@link #start(Properties)} and {@link #stop()}. */
    public boolean isStarted() {
        return _started;
    }

    /**
     * {@link GlobalOpenTelemetry#set(OpenTelemetrySdk)} accepted this instance's pipeline, so the spans a deployment
     * records through the global OpenTelemetry are the spans of this pipeline. {@code false} when the JVM had a global
     * already - the pipeline is then reachable through {@link #openTelemetrySdk()} only - and {@code false} after
     * {@link #stop()}.
     */
    public boolean isGlobalOpenTelemetryInstalled() {
        return _globalInstalled;
    }

    /** How often {@link #start(Properties)} was called, including repeated and failed calls. */
    public int getStartCount() {
        return _startCount.get();
    }

    private static String stringProperty(final Properties properties, final String name, final String defaultValue) {
        final var value = properties.getProperty(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    /** Logs the marker and appends it to the marker file, if the configuration names one. */
    private void write(final Properties properties, final String marker) {
        _LOGGER.info(marker);
        final var file = properties.getProperty(MARKER_FILE_PROPERTY);
        if (file == null || file.isBlank()) {
            _LOGGER.info(marker + ": no " + MARKER_FILE_PROPERTY + " in the configuration, no marker file written");
            return;
        }
        final var path = Path.of(file).toAbsolutePath();
        try {
            final var parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            // The FIRST write of this extension recreates the file, every later one appends: the process that started
            // the pipeline owns the content of the file, so a test never has to delete it. Deleting it from a test JVM
            // cannot be synchronised with the server JVM, which writes its STARTED marker as part of the deployment.
            final var firstWrite = _markerFileFresh.compareAndSet(false, true);
            Files.writeString(path, marker + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    firstWrite ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot write " + marker + " to " + path, ex);
        }
    }
}
