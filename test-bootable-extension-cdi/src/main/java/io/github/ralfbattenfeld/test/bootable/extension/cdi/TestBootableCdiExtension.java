package io.github.ralfbattenfeld.test.bootable.extension.cdi;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import jakarta.enterprise.context.spi.CreationalContext;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Shutdown;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.spi.AfterDeploymentValidation;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.BeforeShutdown;
import jakarta.enterprise.inject.spi.Extension;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A CDI portable extension ({@link Extension}) that starts the test bootable extensions of a deployment from inside the
 * bootable JAR.
 * <p>
 * The class implements the CDI extension interface and is registered through
 * {@code META-INF/services/jakarta.enterprise.inject.spi.Extension}, so the container loads it as a portable extension
 * of the deployment, not as a bean discovered through {@code beans.xml}.
 * <p>
 * In {@link #afterDeploymentValidation(AfterDeploymentValidation, BeanManager)} - the container lifecycle event fired
 * once the CDI container of the deployment has been validated and is up - it asks the {@link BeanManager} for
 * <em>every</em> bean of the deployment that implements {@link ITestBootableExtension} ({@link Any} matches any
 * qualifier, so a bean does not have to be {@code @Default} to be picked up), creates an instance of each of them
 * through the unmanaged API and calls {@link ITestBootableExtension#start(Properties)} on it. On the {@link Shutdown}
 * event, fired while the container is being stopped - a graceful {@code :shutdown} of the bootable server includes it,
 * and the {@link BeforeShutdown} container lifecycle event that follows it is the extension's own safety net -
 * {@link ITestBootableExtension#stop()} is called on every extension that was started, in the reverse of the start
 * order, and the instances the extension created are released again.
 * <p>
 * The extensions are started in a deterministic order: sorted by their bean identifier (bean name, otherwise the
 * implementation class), which is also the order the start-up log line lists them in.
 * <p>
 * A {@code start()} that throws is logged and recorded in {@link #getFailures()} and the remaining extensions are
 * started anyway: the deployment has to come up, otherwise the tests that assert on the extensions cannot run at all.
 * An extension must therefore be idempotent and tolerate a {@code stop()} without a preceding {@code start()}.
 * <p>
 * Starting in {@code AfterDeploymentValidation} rather than in the {@code Startup} event of CDI 4.1 is what makes this
 * work as a portable extension: the container lifecycle event is fired for the deployment that registered the extension
 * and the {@link BeanManager} is handed to the observer.
 * <h2>Configuration passed to {@code start()}</h2> The {@link Properties} handed to each extension are collected by
 * {@link #configuration()}:
 * <ul>
 * <li>the system properties of the server JVM, under their own names, so a test can configure an extension through
 * {@code @BootableExtension(jvmArgs = "-Dtest.bootable.it.marker=value")},</li>
 * <li>the same properties once more with the {@value #PROPERTY_PREFIX} prefix stripped, so an extension reads
 * {@code it.marker} for {@code -Dtest.bootable.it.marker},</li>
 * <li>the properties of the file named by the system property {@value #CONFIG_FILE_PROPERTY}, if any, which win over
 * the system properties.</li>
 * </ul>
 */
public class TestBootableCdiExtension implements Extension {

    /** Prefix of every log line of this extension, so a test can grep the server log for it. */
    public static final String LOG_MARKER = "[TestBootableCdiExtension]";

    /** Prefix stripped from the server system properties before they are passed to {@code start()}. */
    public static final String PROPERTY_PREFIX = "test.bootable.";

    /** System property naming the properties file that is merged into the extension configuration. */
    public static final String CONFIG_FILE_PROPERTY = "test.bootable.config.file";

    private static final Logger _LOGGER = Logger.getLogger(TestBootableCdiExtension.class.getName());

    /**
     * The {@link BeanManager} of the deployment, handed in with the container lifecycle event; the extension uses it to
     * discover and to create/release the beans implementing the extension API.
     */
    private volatile BeanManager _beanManager;

    /** The extensions whose {@code start()} returned normally, in start order. */
    private final List<StartedExtension> _started = new CopyOnWriteArrayList<>();

    /** Bean identifiers of the extensions whose {@code start()} threw. */
    private final List<String> _failures = new CopyOnWriteArrayList<>();

    private final AtomicBoolean _startDone = new AtomicBoolean();

    private final AtomicBoolean _stopDone = new AtomicBoolean();

    private volatile Properties _configuration;

    /**
     * Starts all extension beans of the deployment once its CDI container has been validated, i.e. is up.
     *
     * @param validation
     *            the container lifecycle event of the deployment that registered this extension
     * @param beanManager
     *            the {@link BeanManager} the container passes to a lifecycle observer
     */
    void afterDeploymentValidation(@Observes final AfterDeploymentValidation validation,
            final BeanManager beanManager) {
        _beanManager = beanManager;
        startExtensions();
    }

    /** Stops all extensions when the container is being shut down, contexts still active. */
    void onStop(@Observes final Shutdown shutdown) {
        stopExtensions();
    }

    /**
     * Stops all extensions on the {@link BeforeShutdown} container lifecycle event, which every CDI container fires
     * when it terminates. {@link #stopExtensions()} runs once, so the {@link Shutdown} observer that ran before it is
     * not undone by this safety net.
     */
    void onBeforeShutdown(@Observes final BeforeShutdown beforeShutdown) {
        stopExtensions();
    }

    /**
     * Calls {@code start(Properties)} on every discovered extension, in the order of their bean identifiers. Repeated
     * calls only start the extensions once.
     */
    public void startExtensions() {
        if (!_startDone.compareAndSet(false, true)) {
            _LOGGER.info(LOG_MARKER + " extensions already started, nothing to do");
            return;
        }
        final var configuration = configuration();
        _configuration = configuration;

        final var beans = new ArrayList<Bean<?>>();
        if (_beanManager != null) {
            // @Any matches every qualifier: a bean implementing the API is found in any scope and with
            // any qualifier, it does not have to be @Default
            beans.addAll(_beanManager.getBeans(ITestBootableExtension.class, Any.Literal.INSTANCE));
        }
        final Comparator<Bean<?>> byIdentifier = Comparator.comparing(TestBootableCdiExtension::identifier);
        beans.sort(byIdentifier);
        _LOGGER.info(LOG_MARKER + " found " + beans.size() + " ITestBootableExtension bean(s): "
                + beans.stream().map(TestBootableCdiExtension::identifier).toList());

        for (var bean : beans) {
            start(_beanManager, bean, configuration);
        }
        _LOGGER.info(LOG_MARKER + " started " + _started.size() + " of " + beans.size() + " extension(s), failures: "
                + _failures);
    }

    /**
     * Calls {@code stop()} on every extension that was started, in the reverse of the start order, and releases the
     * instances the extension created for them. Repeated calls stop once.
     */
    public void stopExtensions() {
        if (!_stopDone.compareAndSet(false, true)) {
            return;
        }
        for (var i = _started.size() - 1; i >= 0; i--) {
            stop(_started.get(i));
        }
        _LOGGER.info(LOG_MARKER + " stopped " + _started.size() + " extension(s)");
        _started.clear();
    }

    /**
     * Creates an instance of the bean through the unmanaged API of the {@link BeanManager} - the extension, not the
     * container, owns the instance it creates here - and calls {@code start(Properties)} on it. A bean whose
     * {@code start()} threw is released right away, the instances that were started are released in
     * {@link #stopExtensions()}.
     */
    @SuppressWarnings("unchecked")
    private void start(final BeanManager beanManager, final Bean<?> bean, final Properties configuration) {
        final var identifier = identifier(bean);
        CreationalContext<ITestBootableExtension> creationalContext = null;
        try {
            final var extensionBean = (Bean<ITestBootableExtension>) bean;
            creationalContext = beanManager.createCreationalContext(extensionBean);
            // the unmanaged API of the BeanManager returns the contextual reference as Object
            final var extension = (ITestBootableExtension) beanManager.getReference(extensionBean,
                    ITestBootableExtension.class, creationalContext);
            extension.start(configuration);
            _started.add(new StartedExtension(identifier, extension, creationalContext));
            // released by stopExtensions() now, not here
            creationalContext = null;
            _LOGGER.info(LOG_MARKER + " start() of " + identifier + " with " + configuration.size()
                    + " propert(y|ies) succeeded");
        } catch (RuntimeException | Error ex) {
            _failures.add(identifier);
            _LOGGER.log(Level.SEVERE, LOG_MARKER + " start() of " + identifier + " failed", ex);
        } finally {
            if (creationalContext != null) {
                creationalContext.release();
            }
        }
    }

    private void stop(final StartedExtension started) {
        try {
            started.extension().stop();
            _LOGGER.info(LOG_MARKER + " stop() of " + started.identifier());
        } catch (RuntimeException | Error ex) {
            _LOGGER.log(Level.SEVERE, LOG_MARKER + " stop() of " + started.identifier() + " failed", ex);
        } finally {
            // the extension created the instance through the unmanaged API, so it releases it again
            try {
                started.creationalContext().release();
            } catch (RuntimeException ex) {
                _LOGGER.log(Level.FINE, LOG_MARKER + " releasing " + started.identifier() + " failed", ex);
            }
        }
    }

    /** The bean identifier of an extension: its bean name, else its implementation class. */
    private static String identifier(final Bean<?> bean) {
        final var name = bean.getName();
        return name != null && !name.isBlank() ? name : bean.getBeanClass().getName();
    }

    /**
     * The configuration passed to {@code start()}, see the class documentation for the keys it contains.
     */
    public Properties configuration() {
        final var configuration = new Properties();
        configuration.putAll(System.getProperties());
        for (var name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith(PROPERTY_PREFIX)) {
                configuration.setProperty(name.substring(PROPERTY_PREFIX.length()), System.getProperty(name));
            }
        }
        final var configFile = System.getProperty(CONFIG_FILE_PROPERTY);
        if (configFile != null && !configFile.isBlank()) {
            appendFile(configuration, Path.of(configFile));
        }
        return configuration;
    }

    private void appendFile(final Properties configuration, final Path file) {
        final var fromFile = new Properties();
        try {
            fromFile.load(new StringReader(Files.readString(file, StandardCharsets.UTF_8)));
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, LOG_MARKER + " cannot read " + CONFIG_FILE_PROPERTY + "=" + file
                    + ", continuing with the system properties only", ex);
            return;
        }
        configuration.putAll(fromFile);
        _LOGGER.info(LOG_MARKER + " merged " + fromFile.size() + " propert(y|ies) from " + file);
    }

    /** {@code true} once the start-up of all extensions has been attempted. */
    public boolean isStarted() {
        return _startDone.get();
    }

    /** {@code true} once the extensions have been stopped. */
    public boolean isStopped() {
        return _stopDone.get();
    }

    /** Identifiers of the extensions that are currently started. */
    public List<String> getStartedExtensions() {
        return _started.stream().map(StartedExtension::identifier).toList();
    }

    /** Identifiers of the extensions whose {@code start()} threw. */
    public List<String> getFailures() {
        return List.copyOf(_failures);
    }

    /** The {@link Properties} instance the extensions were started with, {@code null} before start-up. */
    public Properties getConfiguration() {
        return _configuration;
    }

    /**
     * A started extension together with the {@link CreationalContext} its instance was created with, so it can be
     * stopped and the instance the extension owns can be released.
     */
    private record StartedExtension(String identifier, ITestBootableExtension extension,
            CreationalContext<ITestBootableExtension> creationalContext) {
    }
}
