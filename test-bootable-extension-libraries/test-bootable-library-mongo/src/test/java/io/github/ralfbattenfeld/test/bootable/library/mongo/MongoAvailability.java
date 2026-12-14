package io.github.ralfbattenfeld.test.bootable.library.mongo;

import de.flapdoodle.commons.reverse.TransitionWalker;
import de.flapdoodle.commons.reverse.transitions.Start;
import de.flapdoodle.embed.mongo.config.Net;
import de.flapdoodle.embed.mongo.transitions.Mongod;
import de.flapdoodle.embed.mongo.transitions.RunningMongodProcess;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Availability probe of the mongod this module's tests run: every test class of the module starts a real mongod child
 * process - through {@link MongoTestBootableExtension} or through a container the CDI extension starts it in - and that
 * start fails on a machine that cannot run the mongod binary, before a single assertion of the tests is reached. The
 * known reason is the OpenSSL 3 linkage of the published MongoDB 6+ binaries: on a system whose OpenSSL is a different
 * major version (the shared libraries {@code libssl.so.3} / {@code libcrypto.so.3} are then missing), the mongod
 * process dies at exec with "error while loading shared libraries".
 * <p>
 * The probe is the answer of the machine itself, not a guess about it: it starts a mongod of
 * {@link MongoTestBootableExtension#DEFAULT_VERSION} on a free port exactly the way the extension does, and reports the
 * reason when that start fails. The test classes carry it as a {@code @DisabledIf} condition - the same pattern the
 * kafka-toxiproxy ITs use for their external ToxiProxy server - so on a machine that cannot run mongod the tests of
 * this module are skipped with the reason logged here instead of failing on the environmental problem; on a machine
 * that can, the probe passes (its own mongod is stopped again before the tests start theirs) and the tests run as
 * usual.
 * <p>
 * The result is probed once per JVM and cached: the surefire JVM of the unit test and each failsafe JVM of the ITs
 * probe on their own, and the deployment start of an IT then runs the very same start the probe just proved works.
 */
final class MongoAvailability {

    private static final Logger _LOGGER = Logger.getLogger(MongoAvailability.class.getName());

    /**
     * Loggers silenced while the probe runs: a failed start makes de.flapdoodle log the process failure and the
     * rollback of its state machine at SEVERE with a stack trace each - noise for a probe whose only job is the
     * {@code null} / reason answer, and the reason itself is reported by this class instead.
     */
    private static final String[] QUIETED_LOGGERS = { "de.flapdoodle.embed", "de.flapdoodle.commons" };

    private static final AtomicBoolean _probed = new AtomicBoolean();

    /** The reason mongod is unavailable, {@code null} while available - the probe has not run yet or it succeeded. */
    private static volatile String _unavailableReason;

    private MongoAvailability() {
        // statics only
    }

    /** The {@code @DisabledIf} condition of the test classes: {@code true} when this machine cannot run a mongod. */
    public static boolean mongodUnavailable() {
        return unavailableReason() != null;
    }

    /**
     * Why the mongod of this machine cannot run - {@code null} when it can. The probe runs on the first call and its
     * answer is cached for the JVM: the condition is evaluated per test class, and starting (or failing to start) a
     * mongod is worth once per JVM.
     */
    static synchronized String unavailableReason() {
        if (!_probed.get()) {
            _probed.set(true);
            _unavailableReason = probe();
            if (_unavailableReason != null) {
                _LOGGER.warning(() -> "the MongoDB tests of this module are skipped, the mongod of this machine "
                        + "cannot run: " + _unavailableReason + ". The published mongod binaries of MongoDB 6+ are "
                        + "linked against OpenSSL 3 (libssl.so.3 / libcrypto.so.3); make those libraries available "
                        + "to the build (e.g. LD_LIBRARY_PATH pointing at an extracted OpenSSL 3) to run the tests.");
            }
        }
        return _unavailableReason;
    }

    /** Starts and stops a real mongod, the way the extension does: the answer is the reason it failed, if it failed. */
    private static String probe() {
        final int port = freePort();
        final var quiesced = quiesce();
        try {
            final Mongod mongod = Mongod.builder().from(Mongod.instance())
                    .net(Start.to(Net.class).initializedWith(Net.of("127.0.0.1", port, false))).build();
            // The same start the extension runs; the reached state is the handle of the shutdown.
            final TransitionWalker.ReachedState<RunningMongodProcess> running = mongod
                    .start(MongoTestBootableExtension.DEFAULT_VERSION);
            running.close();
            return null;
        } catch (RuntimeException ex) {
            return causeChain(ex);
        } finally {
            unquiesce(quiesced);
        }
    }

    /** A port of the operating system that is free at this moment: the listen port of the probe's mongod. */
    private static int freePort() {
        try (final var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new IllegalStateException("cannot pick a free port for the mongod probe", ex);
        }
    }

    /** The deepest cause of the failure as text: the message a reader needs, without the wrapper stack. */
    private static String causeChain(final Throwable ex) {
        var root = ex;
        // A depth bound instead of a walk until the cause is null: bounded answer, and the walk cannot spin on a
        // chain the Throwable constructors somehow allowed to close a circle.
        for (var depth = 0; root.getCause() != null && depth < 32; depth++) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    /** A silenced logger and the level it had before the probe; the record is the strong reference that keeps it. */
    private record Quiesced(Logger logger, Level level) {
    }

    private static List<Quiesced> quiesce() {
        final var quiesced = new ArrayList<Quiesced>(QUIETED_LOGGERS.length);
        for (final var name : QUIETED_LOGGERS) {
            final var logger = Logger.getLogger(name);
            quiesced.add(new Quiesced(logger, logger.getLevel()));
            logger.setLevel(Level.OFF);
        }
        return List.copyOf(quiesced);
    }

    private static void unquiesce(final List<Quiesced> quiesced) {
        for (final var each : quiesced) {
            each.logger().setLevel(each.level());
        }
    }
}
