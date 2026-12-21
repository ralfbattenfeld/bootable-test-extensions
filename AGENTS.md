# AGENTS.md — guidance for coding agents working in this repository

This repository holds JUnit 5 test extensions that start a **WildFly bootable JAR** for a test, in the same JVM as the
test: `test-bootable-extension-core` (the API: `@BootableExtension` / `@BootableExtensions`, the JUnit 5 runner,
`BootableRunner`, `WildFlyCli`), `test-bootable-extension-cdi` (the portable extension that starts `ITestBootableExtension`
beans of a deployment), `test-bootable-extension-runtime` (the bootable JAR), `test-bootable-extension-libraries`
(the ready-made test resources), `test-bootable-extension-bom` and `test-bootable-extension-docs`.

The most frequent agent task is to **add a new example module** under `test-bootable-examples/`: take a WildFly
quickstart and run it as an integration test (`*IT`) on a bootable JAR provisioned with exactly the layers the
quickstart needs — no Docker, no managed server, no manual CLI step. This file is the recipe for that task.

The same recipe ships as a **distributable agent skill** for consumer projects under
`.agents/skills/bootable-test/` (workflow body, `references/` distilled from the docs pages and the cheat sheet,
`assets/` mirroring `test-bootable-examples/template/`). When a change alters the recipe — new layers, a new library,
changed conventions, new examples — update the skill in the same change; the skill must never contradict this file.
The skill is packaged a second time in the Junie / Claude Code extension `extensions/bootable-test/` (this repo is
the extension marketplace via `.claude-plugin/marketplace.json`); re-copy `.agents/skills/bootable-test/` into
`extensions/bootable-test/skills/` in the same change — `scripts/check-extension-sync.sh` fails the build when the
two copies drift apart.

## Read first

- The three existing examples, end to end — they are the reference implementation:
  - `test-bootable-examples/test-bootable-example-helloworld-mdb/` — a quickstart against an **embedded Artemis
    broker the test starts in its own JVM** (a test resource library, `test-bootable-library-artemis`), plus CLI
    configuration replayed through `WildFlyCli`.
  - `test-bootable-examples/test-bootable-example-opentelemetry-tracing/` — a quickstart whose server subsystem ships
    its data to a **collector the test starts in its own JVM** (the `test-bootable-library-opentelemetry` SDK).
  - `test-bootable-examples/test-bootable-example-ha-singleton-deployment/` — a quickstart with **no CLI script of
    its own**: the layers are its configuration, the test deploys the WAR and asserts through HTTP, the server log and
    the management model.
- The skeleton template: `test-bootable-examples/template/README.md` — the copy-paste starting point for the module
  layout, the three POMs, the harness `web.xml` and the `*IT` skeleton.
- The Galleon layer cheat sheet: `test-bootable-extension-docs/src/main/asciidoc/galleon-layers.adoc` — which layer
  provides which subsystem, verified against the `org.wildfly:wildfly-galleon-pack:42.0.0.Final` feature packs.

## Recipe: adding a new example module

### 0. Shape of the module

Two child modules under a new aggregator module `test-bootable-examples/test-bootable-example-<name>/`:

| Module | Content |
| --- | --- |
| `<name>` | The quickstart application, sources unchanged. |
| `<name>-harness` | The bootable JAR (a WildFly server provisioned with the layers the quickstart needs) and the `*IT` that runs the quickstart on it. |

Plus a `README.md` in the aggregator module directory (see step 5).

### 1. The application module — the quickstart, unchanged

- Copy the quickstart's sources **unchanged**. Do **not** copy the quickstart's own tests / `*IT` classes — the
  example's integration test replaces them (none of the three examples carries them).
- POM conventions (see `template/app-pom.xml` and the `ha-singleton-deployment` app module):
  - packaging `war` (or `ear` for the EAR quickstarts), parent = the module aggregator;
  - `<finalName>` = the context root, i.e. the quickstart name without the version suffix — the URL the test calls is
    `http://localhost:8080/<finalName>`;
  - the Jakarta EE APIs the quickstart compiles against are `provided` scope, versions from the `jakartaee-bom` import
    in the module aggregator POM (`template/example-module-pom.xml`);
  - `maven-war-plugin` with `failOnMissingWebXml=false` when the quickstart carries no `web.xml`.

### 2. The harness module — the bootable JAR and the integration test

The POM is `template/harness-pom.xml`; the essentials:

- parent = the module aggregator, packaging `war`;
- properties: `version.wildfly-maven-plugin` (6.2.0.Final in the current examples), `bootable.jar.name` =
  `${project.artifactId}-bootable.jar`;
- test dependencies: `test-bootable-extension-core` (`${project.version}`, test scope) and `junit-jupiter` (version
  from the root POM); add a test resource library (e.g. `test-bootable-library-artemis`) **only** when the test needs
  a broker / collector / stub in its own JVM;
- **the quickstart WAR must NOT be a dependency of the harness** — a `war`-typed dependency would be assembled into
  the harness WAR as an overlay; the quickstart has to stay a separate deployment the test deploys through the CLI.
  The aggregator's module order builds the application module first, so `../<name>/target/<name>.war` exists when the
  test runs;
- `wildfly-maven-plugin`: `feature-packs` = `org.wildfly:wildfly-galleon-pack:${version.wildfly}`, the `layers` (step
  3), `overwrite-provisioned-server=true` (otherwise a stale `target/server` is reused), `bootable-jar=true`,
  `bootable-jar-name`, bound to the `package` phase (`package` goal);
- `maven-failsafe-plugin` with the `integration-test` and `verify` goals — the bootable JAR is produced in the
  `package` phase, so the test that starts it must run as an integration test;
- an empty `src/main/webapp/WEB-INF/web.xml` (`template/harness-web.xml`): the harness deployment carries no
  application of its own, it only declares the Jakarta EE web application.

### 3. Choose the layers — the judgment part

This is the only genuinely non-mechanical decision of the recipe. Rules:

- Use the cheat sheet (`test-bootable-extension-docs/src/main/asciidoc/galleon-layers.adoc`): map what the
  quickstart uses (servlets, EJB, JMS, JPA, REST, tracing, …) to layer names.
- The `management` layer is **always** required: without the HTTP management interface on 9990 the server has no
  management endpoint and the extension cannot do its graceful `:shutdown`.
- Enable the **minimal** set — Galleon resolves layer dependencies transitively, so never add the full stack. Every
  `<enabled>` element carries a comment saying which part of the quickstart needs the layer (the convention of all
  three examples).
- Proven layer sets (the three examples):
  - `helloworld-mdb` (remote broker): `cdi`, `web-server`, `deployment-scanner`, `management`, `ejb`,
    `messaging-activemq`, `remote-activemq`;
  - `opentelemetry-tracing`: `cdi`, `jaxrs`, `deployment-scanner`, `management`, `opentelemetry`;
  - `ha-singleton-deployment`: `ejb`, `singleton-local`, `web-server`, `deployment-scanner`, `management`.
- When the quickstart's manual steps include CLI configuration (connection factories, defaults, socket bindings), the
  layers replace what they can (subsystems, connectors) and the test replays the rest through `WildFlyCli` — see the
  `HelloWorldMdbRemoteBrokerIT` for that pattern.

### 4. Write the integration test

The skeleton is `template/ExampleIT.java`; the conventions:

- Name the class `<Name>IT` (failsafe picks up `*IT`), in the package
  `io.github.ralfbattenfeld.test.bootable.extension.example.<name-without-separators>`;
- Annotate with `@BootableExtensions({@BootableExtension(bootableJar = ..., installDir = ..., managementPort = 9990,
  startupTimeout = 90, shutdownTimeout = 5)})`. The attributes used by the examples: `bootableJar` and `installDir`
  are **relative to the module base dir** (the failsafe working directory) — `target/<harness>-bootable.jar` and
  `target/bootable-install`; `managementPort` must match the port the `management` layer exposes (9990);
  `startupTimeout` in seconds (the first boot unpacks the install directory); other attributes (`portOffset`,
  `jvmArgs`, `skipShutdown`, `boundTo`, …) are documented on `BootableExtension` of the core module;
- `@TestMethodOrder(MethodOrderer.OrderAnnotation.class)` when the tests build on each other (deploy → observe);
- **Deployment** goes in `@BeforeAll` with its own `new WildFlyCli(MANAGEMENT_PORT)` session — the injected
  `WildFlyCli` parameter belongs to the test *methods*. `cli.execute("deploy " + APP_WAR)` blocks until the
  deployment has started. Replay any further quickstart CLI steps in the same session, before the deploy, when the
  quickstart has a CLI script;
- **Assertions**, in the order the quickstart's own README suggests them — the three patterns of the examples:
  1. *HTTP* — `java.net.http.HttpClient` GET against `http://localhost:8080/<context-root>`. Beware: the context
     root 302-redirects to its trailing-slash form, so request the path where the resource actually is (e.g. `/`
     where `index.html` is served);
  2. *Server log* — poll `<installDir>/standalone/log/server.log` until the quickstart's log line shows up; on
     timeout fail the test with the tail of the log (the `awaitLogEntry` helper of the skeleton);
  3. *Management model* — `cli.execute("...:read-resource(include-runtime=true)")` for runtime state (elected
     providers, runtime attributes) and `cli.execute("ls /deployment")` for the deployment itself; every CLI
     operation fails through a `WildFlyCliException` when the server rejects it;
- the test's Javadoc maps the quickstart's manual steps (server, configuration, deployment, verification) one for one
  onto what the example does — mirror the style of `HaSingletonDeploymentIT`.

### 5. README and registration

- `README.md` in the module directory (`template/example-readme.md`): what the quickstart is and a link to it, the
  module table, the section **"How the manual steps of the quickstart map to the test"** (one numbered entry per
  manual step of the quickstart README / CLI script — the server, the configuration, the deployment, the
  verification), the **"Run it"** commands, and the ports that must be free;
- register the module in `test-bootable-examples/pom.xml` `<modules>`, with a comment like the existing entries;
- add the example to the `test-bootable-examples` row of the module table in the root `README.md`.

### 6. Verify

```bash
mvn clean verify -pl test-bootable-examples/test-bootable-example-<name> -am
```

Success: BUILD SUCCESS and the failsafe report of the harness module shows `errors="0" failures="0"`; the harness
produces `<name>-harness/target/<name>-harness-bootable.jar`. Ports 8080 and 9990 must be free. The full reactor
(`mvn clean verify` at the root) is the final check before handing the change over.

## Pitfalls

- **Context-root redirect**: `http://localhost:8080/<name>` 302-redirects to `http://localhost:8080/<name>/`; assert
  against the trailing-slash path (this broke the first version of `HaSingletonDeploymentIT`).
- **WAR overlay**: never declare the quickstart WAR as a dependency of the harness module.
- **Stale provisioned server**: keep `overwrite-provisioned-server=true`, otherwise the build reuses
  `target/server` from an earlier run with different layers.
- **No `management` layer** → no HTTP management interface → the extension cannot shut the server down gracefully.
- **Surefire vs failsafe**: the test must be `*IT` and run through failsafe — surefire would run it before the
  `package` phase has produced the bootable JAR.
- **Formatting**: Java sources are formatted to 160 columns (`config/eclipse-java-formatter.xml`, enforced by the
  `formatter-maven-plugin`); mirror the comment style and density of the existing examples — the comments explain
  *why* a layer or an assertion is there, in full sentences.