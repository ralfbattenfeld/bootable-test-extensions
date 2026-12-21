# Bootable Test Extensions

JUnit 5 test extensions that start a **WildFly bootable JAR** for a test — in the same JVM as the test — and let a test
declare the resources it needs (an LDAP directory, a database, a Kafka broker, an ActiveMQ broker, an Artemis broker, an OAuth2 provider)
as beans of the deployment under test.

The extension provisions and starts the server around your tests, waits until it is running, hands the test a live
Jakarta EE 11 environment to work against, and shuts the server down again afterwards. The test resources are real
servers running inside the server JVM — no external processes, no Docker, nothing to install.

If you want to run this testing approach in **your own project**: the docs module carries a
[Getting Started](test-bootable-extension-docs/src/main/asciidoc/getting-started.adoc) guide — the ten-minute path
from a Maven project to the first test on a bootable JAR.

If you are an AI coding agent working in this repository: the root `AGENTS.md` documents the recipe for adding a new
example module under `test-bootable-examples/`, and `test-bootable-examples/template/` holds the skeleton template the
recipe starts from.

## Features

- **Bootable JAR lifecycle as a JUnit 5 extension** — annotate a test class with `@BootableExtension` (or several with
  `@BootableExtensions`) and the runner starts the server in `beforeAll` and stops it in `afterAll`.
- **Server reuse** — a second test class reuses a still-running server with the same jar, install dir and management
  port; `skipShutdown = true` keeps it alive on purpose.
- **Rebuilding a stale bootable JAR on request** — `rebuild = true` (or `-Dbootable.rebuild=true`) makes the runner
  detect a stale harness JAR (IDE test runs, `-pl` without `-am`) and fork a Maven build for it before the start.
- **WildFly CLI as an injectable instance** — a test method declares a `WildFlyCli` parameter and runs the very
  commands of the `jboss-cli` console (`deploy target/myapp.war`, `:read-attribute(name=server-state)`, `ls
  /deployment`, ...) against the server the extension started; the session is closed after every test method.
- **Plain runner without JUnit** — `BootableRunner` + `BootableJarConfig` drive the same bootable JAR from any Java
  code.
- **Resource extensions inside the deployment** — a CDI portable extension discovers beans implementing
  `ITestBootableExtension` in the deployment and starts them when the deployment is validated, stops them on shutdown.
- **Ready-made test resources** — an in-memory LDAP directory (UnboundID), H2 and Apache Derby databases with real
  network servers, a KRaft-mode Kafka broker, a ToxiProxy for Kafka chaos testing, embedded ActiveMQ and Artemis brokers
  (JMS queues and topics), a mock OAuth2 / OpenID Connect provider, a WireMock HTTP stub server, an embedded MongoDB
  database (de.flapdoodle.embed.mongo), and an embedded Redis server (jedis-mock) — each a plain JAR a deployment
  depends on.
- **BOM** — declare the versions of the extension modules and of the WildFly / Jakarta EE stack once.

## Modules

| Module | Content |
| --- | --- |
| `test-bootable-extension-core` | The API a test uses: `@BootableExtension` / `@BootableExtensions`, the JUnit 5 runner, the plain `BootableRunner` and `WildFlyCli` — the WildFly CLI as an injectable instance. |
| `test-bootable-extension-runtime` | The WildFly bootable JAR (Jakarta EE 11 / CDI 4.1) the tests run on, built with the `wildfly-maven-plugin` from the WildFly feature pack. |
| `test-bootable-extension-cdi` | The portable extension that discovers the `ITestBootableExtension` beans of a deployment and starts / stops them with the server. |
| `test-bootable-extension-libraries` | Aggregator of the test resource libraries: LDAP, H2, Derby, Kafka, Kafka chaos (ToxiProxy), ActiveMQ, Artemis, OAuth2, MockWebServer HTTP stubs, WireMock HTTP stubs, MongoDB, Redis, OpenTelemetry test SDK (an in-memory telemetry pipeline the deployment records its spans into). |
| `test-bootable-extension-bom` | Bill of Materials with the versions of the modules and of the stack they are built against. |
| `test-bootable-examples` | Aggregator of the examples: `test-bootable-example-helloworld-mdb` (the WildFly quickstart `remote-helloworld-mdb` — a servlet that sends JMS messages, MDBs that consume them — runs as an integration test on a bootable JAR, against the embedded Artemis broker the test starts in its own JVM, no Docker broker, no manual CLI step), `test-bootable-example-messaging-clustering-singleton` (the WildFly quickstart `messaging-clustering-singleton` — a servlet that sends JMS messages, MDBs that consume them, the topic one as a clustered singleton through the delivery group of its jboss-ejb3.xml — runs as an integration test on a bootable JAR, against the embedded Artemis broker the test starts in its own JVM, no manual CLI step), `test-bootable-example-opentelemetry-tracing` (the WildFly quickstart `opentelemetry-tracing` — a Jakarta REST application whose endpoints are traced, the server's instrumentation and an injected `Tracer` — runs as an integration test on a bootable JAR whose opentelemetry subsystem ships the spans to an in-process OTLP collector the test starts in its own JVM, no Docker collector, no manual CLI step), `test-bootable-example-jaxrs-client` (the WildFly quickstart `jaxrs-client` — a Jakarta REST contact resource — runs as an integration test on TWO bootable servers that one test class bootstraps from the same bootable JAR, the second one on a port offset, and drives the contact round trips against both, including the independence of their in-memory repositories), `test-bootable-example-ha-singleton-deployment` (the WildFly quickstart `ha-singleton-deployment` — a `@Startup @Singleton` enterprise bean whose timer runs as a cluster-wide singleton service — runs as an integration test on a bootable JAR whose singleton subsystem elects the provider of the deployment) and `test-bootable-example-helloworld-rs` (the WildFly quickstart `helloworld-rs` — a Jakarta REST application whose `/rest/HelloWorld` endpoint answers "Hello World!" — runs as an integration test on a bootable JAR provisioned with the Jakarta REST stack). |
| `test-bootable-extension-docs` | AsciiDoc documentation, rendered to HTML by the `asciidoctor-maven-plugin`. |

## Requirements

- **Java 21**
- **Maven** 3.9+
- Jakarta EE 11 / WildFly 42 stack (pulled in by the build; the bootable JAR provisions its own server)

## Getting started

Build everything:

```bash
mvn clean install
```

Annotate a test class with the extension and point it at a bootable JAR:

```java
@BootableExtension(
        bootableJar = "target/test-bootable-extension-runtime-bootable.jar",
        managementPort = 9990,
        startupTimeout = 90)
class MyDeploymentIT {

    @Test
    void serverIsRunning() {
        // the WildFly server is up; test against it, e.g. through its management interface
    }
}
```

The runner starts the server before the first test of the class, verifies it through the HTTP management interface
(default port `9990`) and stops it after the last test.

The runner is also a parameter resolver for the WildFly CLI: a test method declares a `WildFlyCli` parameter and runs
the very commands of the `jboss-cli` console against the started server:

```java
@Test
void deployThroughTheCli(WildFlyCli cli) {
    // the injected session is connected to the management interface of the server; it is
    // closed again after the test method
    assertTrue(cli.execute(":read-attribute(name=server-state)").contains("running"));
    cli.execute("deploy target/myapp.war");
}
```

Outside the injection a test opens its own sessions against any management port - `new WildFlyCli(9990)`, optionally
with a host and credentials - and closes them itself.

Without JUnit, the same works through the plain runner:

```java
var config = BootableJarConfig.builder()
        .bootableJar("target/test-bootable-extension-runtime-bootable.jar")
        .installDir("target/bootable-install")
        .managementPort(9990)
        .startupTimeout(90)
        .build();
new BootableRunner().startServer(ServerType.STANDALONE, config);
// ... test against the management interface ...
new BootableRunner().shutdown(config);
```

Key `@BootableExtension` attributes: `bootableJar`, `installDir`, `managementPort`, `portOffset`, `jvmArgs`,
`javaHome`, `startupTimeout`, `shutdownTimeout`, `skipShutdown`, `rebuild`, `boundTo` (`BeforeAll` / `AfterAll`).

## Rebuilding a stale bootable JAR

In a full `mvn verify` reactor run the bootable JAR can never be out of sync - the `package` phase of the harness
module always precedes the failsafe tests. Staleness only bites on IDE test runs and on partial invocations (`-pl`
without `-am`) against a stale `target/`. For those, the runner can detect and rebuild a stale JAR before the start -
on request only, never silently:

```java
// the single test class opts in ...
@BootableExtension(bootableJar = "target/my-harness-bootable.jar", rebuild = true)
// ... or every server of the JVM via -Dbootable.rebuild=true (failsafe argLine, IDE run configuration)
```

The check runs at most once per JAR per JVM: the JAR is stale when it does not exist or when an input of its module -
the module `pom.xml` or anything under `src/main` - is newer than the JAR. A stale JAR triggers a forked
`mvn package -DskipTests` in the module directory of the JAR (the Maven wrapper `./mvnw` when the PATH has no `mvn`);
a JAR that is not a module product is skipped with a warning, and a failing rebuild fails the test with the tail of
the build output. Two properties tune it: `bootable.rebuild.executable` overrides the Maven command (e.g. `mvnd`) and
`bootable.rebuild.timeout` the seconds the test waits (600 by default). See the
[User Guide](test-bootable-extension-docs/src/main/asciidoc/user-guide.adoc) for the full description.

## Test resources for deployments

A deployment can carry a test resource library; the CDI portable extension then starts it with the server and stops it
on shutdown. Configure it through system properties, e.g.
`@BootableExtension(jvmArgs = "-Dtest.bootable.ldap.port=1636 -Dtest.bootable.ldap.baseDn=dc=acme")`.

| Library | Starts in the server JVM | Configuration highlights |
| --- | --- | --- |
| `test-bootable-library-ldap` | UnboundID `InMemoryDirectoryServer` | `ldap.port`, `ldap.baseDn`, `ldap.bindDn`, `ldap.ldif`, `test.bootable.marker.file` |
| `test-bootable-library-h2` | H2 database engine + TCP server | database and port properties, marker file |
| `test-bootable-library-derby` | Apache Derby database behind its DRDA network server | `derby.port`, `derby.address`, `derby.databasesDir`, `derby.database`, `derby.user`, `derby.password`, `derby.initSql`, marker file |
| `test-bootable-library-kafka` | Kafka broker (KRaft, no ZooKeeper) | broker and client properties, marker file |
| `test-bootable-library-kafka-toxiproxy` | ToxiProxy in front of the Kafka broker (chaos testing) | `toxiproxy.host`, `toxiproxy.port`, `toxiproxy.executable`, `toxiproxy.upstream`, marker file |
| `test-bootable-library-activemq` | Embedded ActiveMQ broker (JMS queues and topics) | `activemq.port`, `activemq.address`, `activemq.name`, `activemq.queues`, `activemq.topics`, marker file |
| `test-bootable-library-artemis` | Embedded Apache Artemis broker (JMS queues and topics) | `artemis.port`, `artemis.address`, `artemis.name`, `artemis.queues`, `artemis.topics`, marker file |
| `test-bootable-library-oauth2` | Mock OAuth2 / OIDC provider (Jetty + Nimbus JOSE + JWT) | issuer configuration, marker file |
| `test-bootable-library-wiremock` | WireMock HTTP stub server (Jetty) | `wiremock.port`, marker file |
| `test-bootable-library-mongo` | Embedded MongoDB database (de.flapdoodle.embed.mongo) | `mongo.port`, `mongo.version`, marker file |
| `test-bootable-library-redis` | Embedded Redis server (jedis-mock, RESP protocol in the JVM) | `redis.port`, marker file |

To write your own resource, implement `ITestBootableExtension` (`start(Properties)` / `stop()`) and register it as a
bean in a deployment that carries the CDI module; `TestBootableCdiExtension` starts every such bean when the
deployment is validated.

## Using the BOM

Declare the versions of the extension and of the WildFly / Jakarta EE stack once, by importing the BOM:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.github.ralfbattenfeld</groupId>
            <artifactId>test-bootable-extension-bom</artifactId>
            <version>0.0.4-SNAPSHOT</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

The extension modules can then be declared as `<dependency>` without a version.

## Integrating with your AI agent

The integration recipe of this project — provisioning the bootable JAR, choosing the Galleon layers, writing the
`*IT`, wiring the test resources — ships as a **self-contained agent skill** under
[`.agents/skills/bootable-test/`](.agents/skills/bootable-test/SKILL.md): the workflow body, four reference files
(layer selection, the test-resource libraries, the annotation/API reference, a worked example) and the
copy-paste templates of the two module POMs and the `*IT` skeleton. It needs nothing from this repository at
runtime.

Pick the option that matches the agent tooling of your project:

**Option 1 — Junie / Claude Code extension (the recommended default for Junie CLI and Claude Code).** This
repository doubles as an [extension marketplace](.claude-plugin/marketplace.json); the
[bootable-test extension](extensions/bootable-test/README.md) bundles the skill **plus** the `/migrate-test`
and `/analyse-test-candidates` slash commands, and installs with two commands — no file copying:

```text
/extensions marketplace add ralfbattenfeld/bootable-test-extensions
/extensions install bootable-test
```

(For a local checkout: `/extensions marketplace add /path/to/bootable-test-extensions`.) Choose project scope
to record the extension in `.junie/extensions.json` for the whole team.

**Option 2 — Agent Skills standard (`.agents/skills/`).** The shared cross-agent convention (read by Junie,
Claude Code and other runtimes); one copy works for most setups:

```bash
cp -r .agents/skills/bootable-test <your-project>/.agents/skills/
```

**Option 3 — Claude Code native path.** Claude Code auto-discovers skills under `.claude/skills/`:

```bash
mkdir -p <your-project>/.claude/skills
cp -r .agents/skills/bootable-test <your-project>/.claude/skills/
```

**Option 4 — GitHub Copilot via an instruction pointer.** For Copilot, drop a pointer file so the agent reads the
skill from wherever you keep it — a `.github/copilot-instructions.md` containing e.g. *"Read
`.agents/skills/bootable-test/SKILL.md` and follow its workflow when migrating an application to bootable-JAR
integration tests."* This repository uses the same pattern for itself.

**Option 5 — Any other agent (Cursor, Codex, Windsurf, ...).** Copy the whole package and add a one-liner to
whatever instructions file the tool reads (`.cursor/rules`, `AGENTS.md`, ...): *"When asked to integrate
bootable-test-extensions, read `.agents/skills/bootable-test/SKILL.md` and follow it step by step."*

Once the skill is in place, plain prompts trigger it — for example *"Migrate my application to run as an
integration test on a WildFly bootable JAR"*, or an **analysis request**: *"Analyse the application and list the
candidates for bootable-test test cases — which are already bootable-JAR based, which are embedded-container
tests (e.g. openejb-junit) that assemble the deployment, and which test-resource libraries they would need."*
The skill's analysis mode turns that into the candidate report (see the workflow body of the SKILL.md).

In this repository the skill is discoverable through the agent conventions: `.claude/skills/bootable-test/SKILL.md`
points at it for Claude Code, `.github/copilot-instructions.md` for GitHub Copilot, and `AGENTS.md` (the
example-migration recipe) references it too. The skill is versioned with the release (its asset POMs carry that
version), so re-copy it after upgrading to a newer release. The extension packages its own copy of the skill;
`scripts/check-extension-sync.sh` (run by the build workflow) fails when the packaged copy and the canonical
package under `.agents/skills/` drift apart — when the recipe changes, update the canonical package first and
re-copy it into `extensions/bootable-test/skills/`.

## Building and testing

```bash
# unit tests
mvn clean test

# unit + integration tests; the *IT classes start the bootable JAR built in the package phase
mvn clean verify
```

Integration tests (`*IT`) run with the `maven-failsafe-plugin` after the `package` phase has produced the bootable JAR;
the server's console output is streamed to the Maven console. Java sources are formatted to 160 columns
(`config/eclipse-java-formatter.xml`, enforced by the `formatter-maven-plugin`; skip with `-Dformatter.skip=true`),
and the sources are checked for bug patterns by Error Prone.

The rendered documentation is built by:

```bash
mvn -pl test-bootable-extension-docs package
# target/generated-docs/index.html
```

## Releasing

A release is a version bump and a tag push - everything after that is automated by
[`.github/workflows/release.yml`](.github/workflows/release.yml):

```bash
mvn versions:set -DnewVersion=X.Y.Z -DgenerateBackupPoms=false
bash scripts/check-version-references.sh    # fails and lists the references versions:set cannot touch
# update the listed references, then commit and push

git tag vX.Y.Z && git push origin vX.Y.Z    # triggers the release workflow
```

Pushing the tag `vX.Y.Z` (which must carry the same version as the root POM) runs the release workflow:
it re-runs the version-reference check, imports the GPG signing key, deploys to the Central Portal with
`mvn clean deploy -Prelease` (sources + javadoc jars, signing, upload), creates the GitHub Release on the
tag - attaching `bootable-test-extension-X.Y.Z.zip`, a small zip of the extension (the marketplace
manifest plus the extension directory only, so the unpacked folder works as a
local-directory marketplace) - and republishes the documentation site against the tag. The tests are not
re-run there - the build workflow verifies the same commit on every push to `main`.

What lands in the Central bundle is decided by the reactor, not by POM properties: the workflow deploys
only the reusable artifacts (`core`, `cdi`, `runtime`, `libraries`, `bom`) by excluding every module below
`test-bootable-examples` and the docs module with `-pl '!...'` - Maven's exclusion does not cascade from an
aggregator, so every module path is listed. Note that `maven.deploy.skip=true` (set in the examples
aggregator and the docs POM) does *not* exclude them from the bundle - the `central-publishing-maven-plugin`
ignores that property; it only skips the classic `maven-deploy-plugin`. If you deploy from your notebook
instead of the workflow, use the same exclusion or the whole reactor (including the examples) ends up on
Central:

```bash
examples="$(find test-bootable-examples -name pom.xml | sed 's|/pom.xml$||; s|^|!|' | paste -sd, -)"
mvn -B clean deploy -Prelease -pl "!test-bootable-extension-docs,$examples" -DskipTests
```

Required repository secrets (Settings → Secrets and variables → Actions):

| Secret | Content |
| --- | --- |
| `GPG_PRIVATE_KEY` | the armored private signing key (`gpg --armor --export-secret-keys <key-id>`) |
| `GPG_PASSPHRASE` | the passphrase of that key |
| `CENTRAL_USERNAME` | the Central Portal user token username |
| `CENTRAL_TOKEN` | the Central Portal user token password |

## Project layout

```
.
├── .agents/skills/bootable-test/   # the self-contained agent skill (SKILL.md + references + assets)
├── .claude-plugin/marketplace.json # the extension marketplace manifest (this repo is the marketplace)
├── .claude/skills/bootable-test/   # pointer stub for Claude Code
├── .github/copilot-instructions.md # instructions for GitHub Copilot
├── config/                          # Eclipse formatter config used by the build
├── extensions/bootable-test/        # the Junie / Claude Code extension (skill copy + slash commands)
├── scripts/                         # release helpers: the project version, the version-reference check
│                                    #   and the extension skill-sync check
├── test-bootable-examples/          # the migrated WildFly quickstarts and their harness modules
├── test-bootable-extension-bom/     # Bill of Materials
├── test-bootable-extension-cdi/     # CDI portable extension for ITestBootableExtension beans
├── test-bootable-extension-core/    # @BootableExtension, JUnit 5 runner, BootableRunner
├── test-bootable-extension-docs/    # AsciiDoc documentation
├── test-bootable-extension-libraries/
│   ├── test-bootable-library-ldap/  # in-memory LDAP directory (UnboundID)
│   ├── test-bootable-library-h2/    # H2 database + TCP server
│   ├── test-bootable-library-derby/ # Apache Derby database + DRDA network server
│   ├── test-bootable-library-kafka/ # Kafka broker (KRaft)
│   ├── test-bootable-library-kafka-toxiproxy/ # ToxiProxy in front of the broker (chaos testing)
│   ├── test-bootable-library-activemq/ # embedded ActiveMQ broker (JMS queues and topics)
│   ├── test-bootable-library-artemis/ # embedded Apache Artemis broker (JMS queues and topics)
│   ├── test-bootable-library-oauth2/# mock OAuth2 / OIDC provider
│   ├── test-bootable-library-wiremock/# WireMock HTTP stub server
│   ├── test-bootable-library-mongo/ # embedded MongoDB database (de.flapdoodle.embed.mongo)
│   └── test-bootable-library-redis/ # embedded Redis server (jedis-mock)
└── test-bootable-extension-runtime/ # the WildFly bootable JAR the tests run on
```

## License

This project is licensed under the [Apache License 2.0](LICENSE).