# Worked example: ha-singleton-deployment, end to end

The simplest of the five migrated quickstarts of the upstream repository
(`test-bootable-examples/test-bootable-example-ha-singleton-deployment/`) — the best starting point to copy. The
quickstart is a `@Startup @Singleton` enterprise bean whose `@ScheduleExpression` timer runs as a cluster-wide
singleton service. Its manual run needs a server whose profile carries the singleton subsystem and the WAR deployed
onto it — **no CLI script at all**. The example maps the manual steps one for one:

- **The server** — the bootable JAR provisions the layers the quickstart needs: `ejb` (the singleton bean and its
  timer service), `singleton-local` (the singleton election of a single node — the cluster election of one node,
  exactly what the quickstart's standalone run does), `web-server`, `deployment-scanner` and `management`. The layers
  *are* the configuration; there is nothing to replay.
- **The deployment** — `cli.execute("deploy ...")` in a `@BeforeAll`, the same command the jboss-cli console runs; it
  blocks until the deployment has started and the timer registered with the singleton subsystem.
- **The verification** — the assertions of the quickstart's own README: the static page answers, the timer logs its
  run in the server log, the primary provider of the singleton deployment is determined through the CLI operation the
  README documents — and it is this node.

The full walkthrough of all five examples (including the ones with a CLI script and a test-resource broker) is the
Quickstart Examples page of the published docs:
<https://ralfbattenfeld.github.io/bootable-test-extensions/examples.html>.

## The modules

```
test-bootable-example-ha-singleton-deployment/
├── ha-singleton-deployment/              the quickstart, sources unchanged
└── ha-singleton-deployment-harness/
    ├── pom.xml                           the bootable JAR (the layers above)
    └── src/test/java/.../HaSingletonDeploymentIT.java
```

The aggregator lists the application module first, so `../ha-singleton-deployment/target/ha-singleton-deployment.war`
exists when the test deploys it.

## The harness POM

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>io.github.ralfbattenfeld</groupId>
        <artifactId>test-bootable-example-ha-singleton-deployment</artifactId>
        <version>0.0.3-SNAPSHOT</version>
    </parent>

    <artifactId>ha-singleton-deployment-harness</artifactId>
    <packaging>war</packaging>

    <properties>
        <version.wildfly-maven-plugin>6.2.0.Final</version.wildfly-maven-plugin>
        <bootable.jar.name>${project.artifactId}-bootable.jar</bootable.jar.name>
    </properties>

    <dependencies>
        <dependency>
            <groupId>io.github.ralfbattenfeld</groupId>
            <artifactId>test-bootable-extension-core</artifactId>
            <version>${project.version}</version>
            <scope>test</scope>
        </dependency>
        <dependency>
            <groupId>org.junit.jupiter</groupId>
            <artifactId>junit-jupiter</artifactId>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.wildfly.plugins</groupId>
                <artifactId>wildfly-maven-plugin</artifactId>
                <version>${version.wildfly-maven-plugin}</version>
                <configuration>
                    <feature-packs>
                        <feature-pack>
                            <location>org.wildfly:wildfly-galleon-pack:${version.wildfly}</location>
                        </feature-pack>
                    </feature-packs>
                    <layers>
                        <enabled>ejb</enabled>
                        <enabled>singleton-local</enabled>
                        <enabled>web-server</enabled>
                        <enabled>deployment-scanner</enabled>
                        <enabled>management</enabled>
                    </layers>
                    <overwrite-provisioned-server>true</overwrite-provisioned-server>
                    <bootable-jar>true</bootable-jar>
                    <bootable-jar-name>${bootable.jar.name}</bootable-jar-name>
                </configuration>
                <executions>
                    <execution>
                        <id>build-bootable-jar</id>
                        <phase>package</phase>
                        <goals>
                            <goal>package</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>

            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-failsafe-plugin</artifactId>
                <executions>
                    <execution>
                        <goals>
                            <goal>integration-test</goal>
                            <goal>verify</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
        </plugins>
    </build>
</project>
```

In the real module every `<enabled>` element carries a comment saying which part of the quickstart needs the layer
(shortened in the listing above). `${version.wildfly}` is `42.0.0.Final` in the upstream aggregator; a consumer
project declares the property (or a direct version) itself. The POM carries the three conventions of every harness:
the layers with their comments, `management` always, `overwrite-provisioned-server=true` so a stale `target/server`
is never reused, and failsafe — the bootable JAR is produced in the `package` phase, so the test runs as an
integration test. The harness also carries an empty `src/main/webapp/WEB-INF/web.xml` declaring the Jakarta EE web
application.

## The integration test

```java
package io.github.ralfbattenfeld.test.bootable.extension.example.hasingletondeployment;

import static io.github.ralfbattenfeld.test.bootable.extension.example.hasingletondeployment.HaSingletonDeploymentIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.hasingletondeployment.HaSingletonDeploymentIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.hasingletondeployment.HaSingletonDeploymentIT.MANAGEMENT_PORT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.WildFlyCli;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly quickstart ha-singleton-deployment as an integration test: the quickstart - a {@code @Startup @Singleton}
 * enterprise bean whose {@code @ScheduleExpression} timer runs as a cluster-wide singleton service - runs on the
 * bootable JAR this module builds, with no Docker cluster, no managed server and no manual CLI step in between.
 * <p>
 * The quickstart carries no CLI script of its own; its configuration is the server profile it runs on - the
 * standalone-ha profile of a cluster, or the standalone profile on a single node where the singleton is elected by the
 * local election policy. This test maps those manual steps one for one:
 * <ul>
 * <li><b>The server</b> - the bootable JAR provisions the layers the quickstart needs: the EJB container (the singleton
 * bean and its timer service), the local singleton subsystem (the singleton election of a single node, exactly what the
 * quickstart's standalone run does), the servlet container and the deployment scanner. The singleton subsystem of the
 * quickstart's deployment is elected like on a cluster - the local election is the cluster election of a single
 * node.</li>
 * <li><b>The deployment</b> - the unmodified quickstart WAR deploys through {@code cli.execute("deploy ...")}, the same
 * command the jboss-cli console runs; the command blocks until the deployment has started, the singleton bean activated
 * and its timer registered with the singleton subsystem.</li>
 * </ul>
 * The assertions are the ones of the quickstart's own README - the static page answers, the timer logs its run in the
 * server log, and the primary provider of the singleton deployment is determined through the CLI - extended by the fact
 * that this node is the provider: the singleton runs here. Named *IT so failsafe runs it in the integration-test phase,
 * after the wildfly-maven-plugin has produced the bootable JAR in the package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("ha-singleton-deployment quickstart on a bootable server with the local singleton election")
class HaSingletonDeploymentIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/ha-singleton-deployment-harness-bootable.jar";
    static final String INSTALL_DIR = "target/bootable-install";
    static final int MANAGEMENT_PORT = 9990;

    /** The quickstart WAR the before-all deploys; built by the sibling module of the aggregator. */
    private static final String APP_WAR = "../ha-singleton-deployment/target/ha-singleton-deployment.war";

    /** The static page of the quickstart, on the default HTTP port of the server. */
    private static final String APP_BASE_URL = "http://localhost:8080/ha-singleton-deployment";

    /**
     * The server log of the provisioned server: the singleton assertions read it, as a reader of the log would in the
     * manual run of the quickstart.
     */
    private static final Path SERVER_LOG = Path.of(INSTALL_DIR, "standalone", "log", "server.log");

    /** How long the singleton may take to start: the timer fires every 5 seconds, but the election comes first. */
    private static final Duration SINGLETON_TIMEOUT = Duration.ofSeconds(60);

    /**
     * Deploys the quickstart WAR. The before-all opens its own CLI session - the injected {@link WildFlyCli} parameters
     * belong to the test methods - and closes it with the block; every operation fails the class through a
     * WildFlyCliException if the server rejects it, so a broken deployment never reaches a test.
     */
    @BeforeAll
    static void deploy() {
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT)) {
            // The quickstart WAR deploys onto the running server; 'deploy' blocks until the deployment has
            // started, the @Startup singleton bean activated and its timer registered with the singleton
            // subsystem of the server.
            cli.execute("deploy " + APP_WAR);
        }
    }

    @Test
    @Order(1)
    @DisplayName("the static page of the quickstart answers, as the quickstart's own IT checks")
    void indexPageIsAvailable() throws Exception {
        // The context root redirects to its trailing-slash form, where the servlet container serves the
        // index.html of the quickstart.
        final var body = get("/");
        assertTrue(body.contains("deployed successfully"), () -> "unexpected servlet response: " + body);
    }

    @Test
    @Order(2)
    @DisplayName("the singleton's timer is initializing and runs every 5 seconds")
    void singletonTimerRuns() throws Exception {
        // What the quickstart logs once, when the singleton service starts on this node: the timer of the
        // quickstart registers itself with the singleton subsystem.
        awaitLogEntry("SingletonTimer is initializing.");
        // What the quickstart logs on every fire of the timer - every 5 seconds, per its ScheduleExpression:
        // the timer service of the singleton deployment really runs, elected as a singleton.
        awaitLogEntry("SingletonTimer: Hello World!");
    }

    @Test
    @Order(3)
    @DisplayName("the primary provider of the singleton deployment is this node, as the quickstart's README determines it")
    void primaryProviderIsThisNode(WildFlyCli cli) {
        // The CLI operation of the quickstart's README: the runtime resource of the deployment under the
        // singleton subsystem carries the elected providers and tells which one is the primary.
        final var output = cli.execute(
                "/subsystem=singleton/singleton-policy=default/deployment=ha-singleton-deployment.war:read-resource(include-runtime=true)");
        assertTrue(output.contains("\"is-primary\" => true"),
                () -> "the singleton deployment is not primary on this node: " + output);
        assertTrue(output.contains("\"primary-provider\""),
                () -> "the singleton deployment has no primary provider: " + output);
        assertTrue(output.contains("\"providers\""), () -> "the singleton deployment has no provider: " + output);
    }

    @Test
    @Order(4)
    @DisplayName("the deployed quickstart WAR shows up in the management model of the running server")
    void deployedWarIsVisible(WildFlyCli cli) {
        // The injected CLI of the test method: the deployment the before-all made is part of the server model.
        assertTrue(cli.execute("ls /deployment").contains("ha-singleton-deployment.war"));
    }

    /** The GET of the static page of the quickstart, with the status check of the quickstart's own test. */
    private static String get(final String path) throws IOException, InterruptedException {
        try (final var client = HttpClient.newHttpClient()) {
            final var response = client.send(HttpRequest.newBuilder(URI.create(APP_BASE_URL + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), () -> "GET " + path + " responded with " + response.statusCode());
            return response.body();
        }
    }

    /**
     * Polls the server log until the entry of the singleton shows up in it, and fails the test with the tail of the log
     * when the singleton did not run in time. The log is the only place the quickstart reports its singleton, so the
     * test reads it the way a person running the quickstart by hand would.
     */
    private static void awaitLogEntry(final String entry) throws IOException, InterruptedException {
        final var deadline = System.nanoTime() + SINGLETON_TIMEOUT.toNanos();
        var log = "";
        while (System.nanoTime() < deadline) {
            log = Files.readString(SERVER_LOG);
            if (log.contains(entry)) {
                return;
            }
            Thread.sleep(250);
        }
        fail("the server did not log '" + entry + "' within " + SINGLETON_TIMEOUT.toSeconds() + " s; " + SERVER_LOG
                + " ends with: " + log.substring(Math.max(0, log.length() - 500)));
    }
}
```

The three assertion patterns of this example are the three the recipe uses everywhere:

1. **HTTP** — the JDK `HttpClient` against `http://localhost:8080/<context-root>`; request the trailing-slash path —
   the context root 302-redirects to it.
2. **Server log** — poll `<installDir>/standalone/log/server.log` until the quickstart's log line shows up; on
   timeout, fail with the tail of the log.
3. **Management model** — `cli.execute("...:read-resource(include-runtime=true)")` for runtime state,
   `cli.execute("ls /deployment")` for the deployment itself; every CLI operation fails through a `WildFlyCliException`
   when the server rejects it.

## Running it

```bash
mvn clean verify -pl test-bootable-examples/test-bootable-example-ha-singleton-deployment -am
```

Success: BUILD SUCCESS and the failsafe report of the harness module shows `errors="0" failures="0"`. Ports 8080 and
9990 must be free; the first run provisions the server and takes a while.