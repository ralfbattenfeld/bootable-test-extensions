package io.github.ralfbattenfeld.test.bootable.extension.example.ejbmultipleserver;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.WildFlyCli;
import java.util.Date;
import java.util.Properties;
import javax.naming.Context;
import javax.naming.InitialContext;
import org.jboss.as.quickstarts.ejb.multi.server.app.MainApp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly quickstart ejb-multi-server as an integration test that bootstraps THREE servers: the MainApp
 * application calls the AppOne and AppTwo applications that live on the OTHER two servers over remote EJB. All three
 * servers start from the SAME bootable JAR - each extracted into its own install dir and running on its own port
 * offset - with no managed server, no domain and no manual CLI step.
 *
 * <p>
 * The quickstart is a DOMAIN quickstart: its install-domain.cli builds a WildFly domain with server-groups and
 * profiles and defines the cross-server remoting at the domain level. The bootable framework runs STANDALONE servers,
 * so this test cannot replay that script; it rebuilds the same cross-server EJB setup on standalone servers through
 * the management CLI:
 * <ul>
 * <li><b>The three servers</b> - the three {@link BootableExtension} entries of the annotation: the same
 * {@code ejb-multi-server-harness-bootable.jar} three times. app-main runs on the default ports (HTTP 8080,
 * management 9990), app-one on a port offset of 100 (HTTP 8180, management 10090) and app-two on a port offset of 200
 * (HTTP 8280, management 10190). Those are exactly the ports the quickstart's outbound connections point at
 * (remote-ejb-1 to 8180, remote-ejb-2 to 8280), so the port map of the domain is reproduced by the offsets.</li>
 * <li><b>The cross-server remoting</b> - on app-main only, the test adds the two remote-outbound-connections with
 * their Elytron authentication contexts and the outbound socket bindings to app-one and app-two, plus the naming
 * alias, replaying what install-domain.cli does for the {@code full} profile.</li>
 * <li><b>The users</b> - quickuser, quickuser1 and quickuser2 are created in every server's ApplicationRealm. The
 * client authenticates as quickuser against app-main; the two outbound connections authenticate to app-one and
 * app-two as quickuser1 and quickuser2. (WildFly has no management operation to add application users, so this is
 * done out-of-band and the server reloaded - SEE THE createUsers HELPERS BELOW, the least certain part of this test.)</li>
 * <li><b>The deployments</b> - the unmodified quickstart EARs deploy onto their server through
 * {@code cli.execute("deploy ...")}, one CLI session per management port; the command blocks until the deployment has
 * started.</li>
 * <li><b>The verification</b> - the quickstart's own verification: the WildFly EJB client looks up MainApp on
 * app-main and calls {@code invokeAll}, and the returned chain shows MainApp running on app-main and its sub-calls
 * landing on app-one and app-two - the round trip the quickstart's standalone client prints.</li>
 * </ul>
 * Named *IT so failsafe runs it in the integration-test phase, after the wildfly-maven-plugin has produced the
 * bootable JAR in the package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR_MAIN, managementPort = MANAGEMENT_PORT_MAIN, startupTimeout = 90, shutdownTimeout = 5),
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR_ONE, managementPort = MANAGEMENT_PORT_ONE, portOffset = PORT_OFFSET_ONE, startupTimeout = 90, shutdownTimeout = 5),
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR_TWO, managementPort = MANAGEMENT_PORT_TWO, portOffset = PORT_OFFSET_TWO, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("ejb-multi-server quickstart on three bootable servers bootstrapped from one JAR")
class EjbMultiServerIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/ejb-multi-server-harness-bootable.jar";

    /** The three servers start from the same JAR; each gets its own install dir to extract into. */
    static final String INSTALL_DIR_MAIN = "target/bootable-install-main";
    static final int MANAGEMENT_PORT_MAIN = 9990;

    static final String INSTALL_DIR_ONE = "target/bootable-install-one";
    static final int MANAGEMENT_PORT_ONE = 10090;
    /** app-one runs on a port offset of 100: HTTP 8080 becomes 8180, the port remote-ejb-1 points at. */
    static final int PORT_OFFSET_ONE = 100;

    static final String INSTALL_DIR_TWO = "target/bootable-install-two";
    static final int MANAGEMENT_PORT_TWO = 10190;
    /** app-two runs on a port offset of 200: HTTP 8080 becomes 8280, the port remote-ejb-2 points at. */
    static final int PORT_OFFSET_TWO = 200;

    /** The quickstart EARs the before-all deploys onto their servers; built by the sibling application modules. */
    private static final String APP_ONE_EAR = "../ejb-multi-server/app-one/ear/target/ejb-multi-server-app-one.ear";
    private static final String APP_TWO_EAR = "../ejb-multi-server/app-two/ear/target/ejb-multi-server-app-two.ear";
    private static final String APP_MAIN_EAR = "../ejb-multi-server/app-main/ear/target/ejb-multi-server-app-main.ear";

    /** The single password the three ApplicationRealm users and the two outbound connections share. */
    private static final String PASSWORD = "quick-123";

    /**
     * Brings the three servers to the quickstart's running state: configures the EJB subsystem and the cross-server
     * remoting, creates the users, and deploys the three EARs. The before-all opens one CLI session per management
     * port - the injected {@link WildFlyCli} parameters belong to the test methods and to a single server, and this
     * class works with three - and closes them with the block; every operation fails the class through a
     * WildFlyCliException if a server rejects it, so a broken setup never reaches a test.
     */
    @BeforeAll
    static void setUpCrossServerEjb() throws Exception {
        // 1. the EJB subsystem on all three servers: no permission checks on the bean methods (the quickstart sets
        //    this on the default, full and ha profiles) and a strict-max SLSB pool (the quickstart sets it on the
        //    full profile so a scoped-context invocation can commit after the bean is destroyed).
        configureEjb(MANAGEMENT_PORT_MAIN);
        configureEjb(MANAGEMENT_PORT_ONE);
        configureEjb(MANAGEMENT_PORT_TWO);

        // 2. the cross-server remoting on app-main: the outbound connections to app-one and app-two with their
        //    Elytron authentication contexts, the outbound socket bindings, and the naming alias.
        configureCrossServerRemoting();

        // 3. the users in every server's ApplicationRealm, then a reload so the running server picks them up.
        createUsers(INSTALL_DIR_MAIN);
        reload(MANAGEMENT_PORT_MAIN);
        createUsers(INSTALL_DIR_ONE);
        reload(MANAGEMENT_PORT_ONE);
        createUsers(INSTALL_DIR_TWO);
        reload(MANAGEMENT_PORT_TWO);

        // 4. deploy the three EARs onto their server; 'deploy' blocks until the deployment has started.
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT_ONE)) {
            cli.execute("deploy " + APP_ONE_EAR);
        }
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT_TWO)) {
            cli.execute("deploy " + APP_TWO_EAR);
        }
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT_MAIN)) {
            cli.execute("deploy " + APP_MAIN_EAR);
        }
    }

    /**
     * The EJB subsystem settings the quickstart's install-domain.cli applies to the profiles its servers run on.
     */
    private static void configureEjb(final int managementPort) {
        try (final var cli = new WildFlyCli(managementPort)) {
            cli.execute("/subsystem=ejb3:write-attribute(name=default-missing-method-permissions-deny-access, value=false)");
            cli.execute("/subsystem=ejb3:write-attribute(name=default-slsb-instance-pool, value=slsb-strict-max-pool)");
        }
    }

    /**
     * The cross-server remoting on app-main - the standalone equivalent of what install-domain.cli adds to the
     * {@code full} profile: the two outbound socket bindings to app-one (8180) and app-two (8280), the Elytron
     * authentication configurations and contexts (quickuser1 and quickuser2 against the ApplicationRealm), the two
     * remote-outbound-connections that tie them together, and the naming alias for the AppTwo bean.
     *
     * <p>
     * UNVERIFIED: the exact resource addresses and the authentication-context wiring on a standalone server are the
     * first part to confirm against a real run - the quickstart defines these on a domain profile, and the standalone
     * remoting subsystem may name or require them slightly differently.
     */
    private static void configureCrossServerRemoting() {
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT_MAIN)) {
            // the outbound socket bindings: where remote-ejb-connection-1 and -2 connect to.
            cli.execute("/socket-binding-group=standard-sockets/remote-destination-outbound-socket-binding=remote-ejb-1:add(host=localhost, port=8180)");
            cli.execute("/socket-binding-group=standard-sockets/remote-destination-outbound-socket-binding=remote-ejb-2:add(host=localhost, port=8280)");

            // connection 1: app-one, authenticating as quickuser1.
            cli.execute("/subsystem=elytron/authentication-configuration=auth_config1:add(authentication-name=quickuser1, authorization-name=quickuser1, credential-reference={clear-text=" + PASSWORD + "}, realm=\"ApplicationRealm\")");
            cli.execute("/subsystem=elytron/authentication-context=auth_context1:add(match-rules=[{authentication-configuration=auth_config1}])");
            cli.execute("/subsystem=remoting/remote-outbound-connection=remote-ejb-connection-1:add(outbound-socket-binding-ref=remote-ejb-1, authentication-context=auth_context1)");

            // connection 2: app-two, authenticating as quickuser2.
            cli.execute("/subsystem=elytron/authentication-configuration=auth_config2:add(authentication-name=quickuser2, authorization-name=quickuser2, credential-reference={clear-text=" + PASSWORD + "}, realm=\"ApplicationRealm\")");
            cli.execute("/subsystem=elytron/authentication-context=auth_context2:add(match-rules=[{authentication-configuration=auth_config2}])");
            cli.execute("/subsystem=remoting/remote-outbound-connection=remote-ejb-connection-2:add(outbound-socket-binding-ref=remote-ejb-2, authentication-context=auth_context2)");

            // the naming alias that lets MainAppBean look AppTwo up without a direct dependency on the app name.
            cli.execute("/subsystem=naming/binding=java\\:global\\/AliasAppTwo:add(binding-type=lookup, lookup=\"ejb:ejb-multi-server-app-two/ejb//AppTwoBean!org.jboss.as.quickstarts.ejb.multi.server.app.AppTwo\")");
        }
    }

    /**
     * Creates the three ApplicationRealm users (quickuser, quickuser1, quickuser2) at the shared password in the
     * server rooted at installDir.
     *
     * <p>
     * UNVERIFIED - THE LEAST CERTAIN PART OF THIS TEST. WildFly has no management operation to add application
     * users, and the servers are already running when the before-all fires. The two candidate mechanisms are:
     * (a) run the server's own bin/add-user.sh against the install dir and then reload, or (b) append the users to
     * standalone/configuration/application-users.properties and reload. Neither is confirmed here: add-user.sh may
     * prompt interactively, and a direct file write needs WildFly's password encoding, which this test does not
     * reproduce. This helper is the placeholder to settle first - see the task directions.
     */
    private static void createUsers(final String installDir) throws Exception {
        // TODO: settle the user-creation mechanism (add-user.sh vs. application-users.properties + encoding).
        throw new UnsupportedOperationException("user creation mechanism not settled yet - see the Javadoc above");
    }

    /**
     * Reloads the server on the given management port so a configuration change that is not runtime-capable (the
     * newly added users) takes effect.
     *
     * <p>
     * UNVERIFIED: whether a standalone server re-reads application-users.properties on :reload, and whether the
     * extension copes with the server restarting under it, are both to be confirmed against a real run.
     */
    private static void reload(final int managementPort) {
        // TODO: confirm :reload is the right operation and that it picks up the new users.
        throw new UnsupportedOperationException("reload mechanism not settled yet - see the Javadoc above");
    }

    @Test
    @Order(1)
    @DisplayName("MainApp on app-main invokes AppOne and AppTwo on the other two servers over remote EJB")
    void mainAppInvokesAcrossServers() throws Exception {
        // The WildFly EJB client the quickstart's standalone client uses: connect to app-main, look MainApp up by its
        // remote component architecture name and call invokeAll. The wildfly-config.xml on the test classpath
        // authenticates the lookup as quickuser against app-main's ApplicationRealm.
        final Properties env = new Properties();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "org.wildfly.naming.client.WildFlyInitialContextFactory");
        env.put(Context.PROVIDER_URL, "remote+http://localhost:8080");

        final String result;
        try (final InitialContext context = new InitialContext(env)) {
            // UNVERIFIED: the application-name segment of the RCL must match how the EAR is named once deployed;
            // 'ejb-multi-server-app-main' mirrors the quickstart, but the standalone deployment name may differ.
            final String rcal = "ejb:ejb-multi-server-app-main/ejb//MainAppBean!" + MainApp.class.getName();
            final MainApp remote = (MainApp) context.lookup(rcal);
            result = remote.invokeAll("Client call at " + new Date());
        }

        // The quickstart's client prints the chain; here we assert it came back and carries the sub-calls. The exact
        // shape (the node names in brackets) depends on how the beans render the caller and the target node on
        // standalone servers, so the assertion stays on the parts that must be present: MainApp and the two targets.
        // UNVERIFIED: tighten this to the exact chain once a real run shows the standalone shape.
        System.out.println("InvokeAll succeed: " + result);
        assertNotNull(result, "MainApp.invokeAll returned no result");
        assertTrue(result.contains("MainApp"), "the result chain does not mention MainApp: " + result);
        assertTrue(result.contains("app1"), "the result chain does not mention the app-one sub-call: " + result);
        assertTrue(result.contains("app2"), "the result chain does not mention the app-two sub-call: " + result);
    }
}