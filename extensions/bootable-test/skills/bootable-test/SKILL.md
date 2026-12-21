---
name: bootable-test
description: Migrates a WildFly or Jakarta EE application (or a WildFly quickstart) to integration testing on a WildFly bootable JAR with the bootable-test-extensions JUnit 5 runner — provisioning the server with the minimal Galleon layers, writing the *IT that deploys and asserts, and wiring embedded test resources (broker, database, HTTP stub, LDAP, ...). Also analyses an existing project and lists the test-migration candidates (already bootable-JAR based, embedded-container tests such as openejb-junit that assemble the deployment, and the test-resource libraries they would need). Use when the user wants to test a Jakarta EE deployment without Docker or a managed server, add @BootableExtension tests, provision a bootable JAR, choose Galleon layers, set up embedded test resources for a deployment, or assess which tests are migration candidates.
---

# Integration testing on a WildFly bootable JAR

A **bootable JAR** is an executable JAR that carries a provisioned WildFly server. The `test-bootable-extension-core`
JUnit 5 runner starts it as a child process in the same JVM as the test, waits for it through the HTTP management
interface, and stops it after the last test — no Docker, no managed server, no manual CLI step. This skill is the
recipe for integrating an application with that approach.

The full documentation is published at
<https://ralfbattenfeld.github.io/bootable-test-extensions/> (User Guide, Library Extensions Guide, Quickstart
Examples, Galleon layers cheat sheet). The reference files next to this SKILL.md carry the parts an agent needs to
act on; this body is the workflow.

## The project at a glance

Maven coordinates: groupId `io.github.ralfbattenfeld` (check Maven Central for the latest release; the POMs
and snippets shipped with this skill carry the project version they were cut from).
Java 21+, Maven 3.9+. The modules a consumer project uses:

| Artifact | What it is | When to use |
| --- | --- | --- |
| `test-bootable-extension-core` | `@BootableExtension` / `@BootableExtensions`, the JUnit 5 runner, `WildFlyCli`, `BootableRunner` | Always, test scope |
| `test-bootable-extension-bom` | BOM importing the extension and stack versions | Recommended, dependencyManagement import |
| `test-bootable-extension-cdi` | CDI portable extension that starts `ITestBootableExtension` beans of a deployment | Only when the deployment itself carries test resources (see step 4) |
| `test-bootable-library-*` | 13 ready-made test resources (ActiveMQ, Artemis, Derby, H2, Kafka, Kafka-ToxiProxy, LDAP, MongoDB, MockWebServer, OAuth2, OpenTelemetry, Redis, WireMock) | Only when the test needs a broker / database / stub |

## Analysis mode — the migration candidate list

Before migrating anything, you can be asked to **analyse** a project instead: scan its build and test sources and
report which tests are candidates for the bootable-JAR approach, without changing any file. For every test (or per
module, when the tests are grouped into scenarios) the report answers three questions:

| Column | How to decide it |
| --- | --- |
| **a) Bootable-JAR based?** | Already migrated: the test class carries `@BootableExtension(s)` (the project depends on `test-bootable-extension-core`) or the module provisions a bootable JAR (`wildfly-maven-plugin` with `bootable-jar=true`). These rows are done — no migration needed. |
| **b) Embedded-container test assembling the deployment?** | The prime migration candidates: a test that runs an in-JVM container and builds the deployment programmatically — openejb-junit (`OpenEJBRunner`, OpenEJB `@Deployment` archives), Arquillian embedded (`@ArquillianResources`, embedded container), Weld SE (`@Container`), TomEE embedded, or plain in-JUnit container bootstrapping. These assert against a container that is not the real server — exactly what the bootable JAR replaces. |
| **c) Library extensions required?** | Map the external services the deployment talks to (JMS broker, database, third-party HTTP API, LDAP directory, tracing collector, cache, ...) to the test resource libraries (`references/libraries.md`): name the library and the wiring mode (A — resource in the server JVM, or B — resource in the test JVM), or "none — pure HTTP/log/management assertions". |

How to scan: the `*Test` / `*IT` / `*TestCase` sources under each module's `src/test`; the POMs — embedded-container
and test-framework dependencies (`org.apache.openejb:openejb-junit`, `openejb-container`, `arquillian-*`,
`weld-se-*`, `tomee-embedded`, ...) versus `test-bootable-extension-*` — and the step-1 facts about what the
application uses. Deliver a table (test class | module | a) bootable-based | b) embedded test + framework |
c) libraries required) plus a one-line migration note per candidate: which layers it would need and which manual
steps its `*IT` would have to replay. Analysis is read-only; when the user then wants a candidate migrated, follow
the workflow below.

## Workflow

### Step 1 — Gather the facts about the application

Answer these before writing anything; every later decision follows from them.

1. **What does the application use?** Servlets / static web, EJB, CDI, JMS, JPA + datasource, JAX-RS, tracing,
   security, clustering... — this decides the Galleon layers (see `references/layer-selection.md`).
2. **Does it need external services?** A JMS broker, a database, a third-party HTTP API, an LDAP directory... —
   this decides whether a test resource library is needed and which (see `references/libraries.md`).
3. **What are the manual run steps?** The application's own README / CLI script: starting the server, configuring it
   (connection factories, socket bindings, defaults), deploying the archive, verifying. The test maps those manual
   steps one for one — this mapping is the core of the recipe, and the test's Javadoc should state it.
4. **How is it verified?** An HTTP response, a log line, the management model — these become the assertions (three
   patterns, step 3).

### Step 2 — Provision the bootable JAR (the harness module)

Use the **two-module pattern**: the application in one module (sources unchanged), the bootable JAR plus the `*IT` in
a second **harness** module. In a multi-module consumer build the aggregator lists the application module first, so
`../<name>/target/<name>.war` exists when the test deploys it.

The harness essentials (full template in `assets/harness-pom.xml`):

- `wildfly-maven-plugin` (`package` goal) bound to the `package` phase, with
  - `feature-packs`: `org.wildfly:wildfly-galleon-pack:${version.wildfly}` (42.0.0.Final as of this writing),
  - `layers`: the **minimal** set the application needs — Galleon resolves layer dependencies transitively, never add
    the full stack; every `<enabled>` element carries a comment saying which part of the application needs it,
  - `overwrite-provisioned-server=true` (otherwise a stale `target/server` is reused),
  - `bootable-jar=true` and `bootable-jar-name=${project.artifactId}-bootable.jar`.
- `maven-failsafe-plugin` with the `integration-test` and `verify` goals: the bootable JAR is produced in the
  `package` phase, so the test that starts it must run as an integration test through failsafe — surefire would run
  it before the JAR exists.
- Test dependencies: `test-bootable-extension-core` (test scope) and `junit-jupiter`; add a test resource library
  **only** when the test JVM itself needs a resource (step 4, mode B).
- An empty `src/main/webapp/WEB-INF/web.xml` (`assets/harness-web.xml`): the harness deployment carries no
  application of its own, it only declares the Jakarta EE web application.
- The `management` layer is **always** required: without the HTTP management interface on 9990 the extension cannot
  verify startup and cannot do its graceful `:shutdown`.

**Pitfall**: never declare the application WAR as a dependency of the harness module — a `war`-typed dependency
would be assembled into the harness WAR as an overlay; the application has to stay a separate deployment the test
deploys through the CLI.

### Step 3 — Write the integration test

The skeleton is `assets/ExampleIT.java` (tokens `@name@`, `@Name@`, `@package@`, `@summary@` to replace). The
conventions:

- Name the class `<Name>IT` (failsafe picks up `*IT`).
- Annotate with
  `@BootableExtensions({@BootableExtension(bootableJar = "target/<harness>-bootable.jar", installDir = "target/bootable-install", managementPort = 9990, startupTimeout = 90, shutdownTimeout = 5)})`.
  The paths are relative to the module base dir — the failsafe working directory. `startupTimeout` in seconds: the
  first boot unpacks the install directory and is slow. Full attribute reference: `references/annotation-reference.md`.
- **Deployment** goes in `@BeforeAll` with its own `new WildFlyCli(MANAGEMENT_PORT)` session — the injected
  `WildFlyCli` parameter belongs to the test *methods*. `cli.execute("deploy " + APP_WAR)` blocks until the
  deployment has started. Replay any further manual CLI steps of the application in the same session, **before** the
  deploy, when it has a CLI script.
- Test methods may declare a `WildFlyCli cli` parameter for CLI commands (only works when the test class describes
  exactly one server; multi-server classes open their own sessions).
- **Assertions**, in the order the application's own README suggests them — the three patterns:
  1. *HTTP* — `java.net.http.HttpClient` GET against `http://localhost:8080/<context-root>`. Beware: the context
     root 302-redirects to its trailing-slash form, so request the path where the resource actually is.
  2. *Server log* — poll `<installDir>/standalone/log/server.log` until the application's log line shows up; on
     timeout fail with the tail of the log.
  3. *Management model* — `cli.execute("...:read-resource(include-runtime=true)")` for runtime state and
     `cli.execute("ls /deployment")` for the deployment; every CLI operation fails through a `WildFlyCliException`
     carrying the server's output.
- `@TestMethodOrder(MethodOrderer.OrderAnnotation.class)` when the tests build on each other (deploy → observe).
- The test's Javadoc maps the application's manual steps (server, configuration, deployment, verification) one for
  one onto what the test does.

### Step 4 — Test resources when the application needs them

Three wiring modes; pick by where the resource must live relative to the code under test
(details and all 13 libraries: `references/libraries.md`):

- **Mode A — resource in the server JVM** (the default for a deployment that uses it): the library and
  `test-bootable-extension-cdi` are dependencies *of the application*; `TestBootableCdiExtension` starts every
  `ITestBootableExtension` bean with the server and stops it on shutdown. Configure endpoints through
  `@BootableExtension(jvmArgs = "-Dtest.bootable.<lib>.<key>=...")`; the test asserts through the application's own
  surface (HTTP, log, management model) or through a marker file
  (`-Dtest.bootable.marker.file=...`) that survives the server.
- **Mode B — resource in the test JVM**: the harness test constructs the extension itself
  (`new XTestBootableExtension()`, `start(properties)` / `stop()` in `@BeforeAll` / `@AfterAll`) — for resources the
  *server* connects to as an external service (a remote broker on a fixed port the application's CLI script
  hardcodes) or that the test itself drives with the bean's client API. Reference:
  `HelloWorldMdbRemoteBrokerIT` of this repository's helloworld-mdb example.
- **Mode C — resource injected by a CDI container** (Weld SE / TomEE): the library's own tests use this to exercise
  the bean inside a container; relevant only when the code under test is a plain CDI application without WildFly.

A custom resource is one class: implement `ITestBootableExtension` (`start(Properties)` / `stop()`), make it a bean
(`@ApplicationScoped`), and mode A picks it up. Contract: deterministic start order (bean identifier), reverse stop
order, a failing `start()` does not take the deployment down, `stop()` must tolerate no preceding `start()`.

### Step 5 — Run and verify

```bash
mvn clean verify                      # from the reactor root, or
mvn clean verify -pl <harness-module> -am   # the subset, -am builds the required sibling modules
```

Success: BUILD SUCCESS, the failsafe report of the harness module shows `errors="0" failures="0"`, and the harness
produces `target/<name>-harness-bootable.jar`. Ports 8080 (HTTP) and 9990 (management) must be free; the first run
provisions the server (downloads the Galleon feature pack) and takes a while. When building a single module with
`-pl` **without** `-am`, the sibling `0.0.2` artifacts must already be installed (`mvn install`) — otherwise Maven
looks for them on Central and fails.

## Pitfalls

- **Context-root redirect**: `http://localhost:8080/<name>` 302-redirects to the trailing-slash form; assert against
  the trailing-slash path.
- **WAR overlay**: never declare the application WAR as a dependency of the harness module.
- **Stale provisioned server**: keep `overwrite-provisioned-server=true`.
- **No `management` layer** → no HTTP management interface → no graceful shutdown.
- **Surefire vs failsafe**: the test must be `*IT` and run through failsafe — the bootable JAR exists only after the
  `package` phase.
- **Standalone `-pl` builds** without `-am` fail to resolve the sibling artifacts (see step 5).
- **Topic races**: messages published to a topic before the MDB's subscription exists on the broker are dropped
  forever — wait for the subscription (e.g. broker `bindingQuery`) or republish while consumption has not completed.
- **Fixed ports collide** as soon as two builds run in parallel: leave library ports at `0` (OS picks) and read the
  actual endpoint back; a fixed `managementPort` or library port is the usual cause of two builds interfering.

## References and assets

- `references/layer-selection.md` — the feature → layer decision table, the proven layer sets of the five migrated
  quickstarts, and the full layer list (verified against `wildfly-galleon-pack` 42.0.0.Final).
- `references/libraries.md` — every test resource library: what it starts, its configuration properties, the bean
  API it exposes, and the three wiring modes with examples.
- `references/annotation-reference.md` — every `@BootableExtension` attribute, `@BootableExtensions` (multiple
  servers), the `WildFlyCli` API, `BootableRunner` / `BootableJarConfig` for running outside JUnit, server reuse,
  troubleshooting.
- `references/worked-example.md` — one complete example end to end: module layout, harness POM, integration test.
- `assets/` — copy-paste templates for the consumer project: `app-pom.xml`, `example-module-pom.xml`,
  `harness-pom.xml`, `harness-web.xml`, `ExampleIT.java`, `example-readme.md`. Replace the tokens `@name@`
  (the application name in kebab-case), `@Name@` (PascalCase), `@package@` (package segment), `@summary@`
  (one sentence on what the application does) and `@quickstart-url@` (the upstream URL).

## Installing this skill in a consumer project

Copy this whole directory (`SKILL.md` + `references/` + `assets/`) into the skill directory of the agent runtime
the project uses — e.g. `.claude/skills/bootable-test/` for Claude Code, or the runtime's equivalent. The skill is
self-contained; it does not need this repository at runtime.