# Annotation and API reference

Everything of `test-bootable-extension-core` a test or a build step touches: the `@BootableExtension` attributes,
`@BootableExtensions` for multiple servers, the `WildFlyCli` API, `BootableRunner` / `BootableJarConfig` for running
outside JUnit, and server reuse.

## `@BootableExtension` attributes

| Attribute | Default | Meaning |
| --- | --- | --- |
| `bootableJar` | `""` | Path to the bootable JAR the runner starts (required in practice). Relative to the module base dir — the surefire/failsafe working directory. |
| `deployment` | `""` | A deployment (e.g. a WAR) the server deploys while it boots; becomes the `--deployment=` argument of the bootable JAR. |
| `cliScript` | `""` | A CLI script the server runs while it boots; becomes the `--cli-script=` argument. |
| `propertiesFile` | `""` | A properties file passed to the bootable JAR; becomes its `--properties=` argument. |
| `installDir` | `""` | Directory the runner unpacks the JAR into; the server instance lives here (and its `standalone/log/server.log`). |
| `managementPort` | `9990` | Port of the HTTP management interface the runner polls; must match the port the `management` layer exposes. |
| `portOffset` | `0` | Offset added to the ports of the server — the way to run a second server from the same bootable JAR. |
| `jvmArgs` | `""` | JVM arguments of the server, e.g. the `-D` system properties that configure your test resources. |
| `javaHome` | `""` | JDK the server runs on; defaults to the JVM of the test. |
| `bindAddress` | `""` | Bind address hint the launcher resolves the addresses of the server against. |
| `startupTimeout` | `30` | Seconds the runner waits for the management interface. Use `90` for harnesses: the first boot unpacks the install directory. |
| `shutdownTimeout` | `1` | Seconds the runner waits for a graceful shutdown; the examples use `5`. |
| `skipShutdown` | `false` | Leaves the server running after the class, so a following test class with the same JAR, install directory and management port reuses it. |
| `continueIfStarted` | `false` | Attaches to a server that already runs on the management port instead of failing the test. |
| `shutdownIfStarted` | `false` | Shuts a leftover server on the management port down before the runner starts its own. |
| `rebuild` | `false` | Rebuilds the bootable JAR before the start when it is stale — missing, or the module `pom.xml` / `src/main` newer than the JAR. On request only: the attribute, or `-Dbootable.rebuild=true` for every server of the JVM. See "Rebuilding a stale bootable JAR" below. |
| `debugPort` | `0` | Remote debugging port of the server JVM (JPDA, suspend = false); `0` leaves debugging off. |
| `boundTo` | `BeforeAll` | `BeforeAll`: start in `beforeAll`, stop in `afterAll`. `AfterAll`: the test starts the server itself, the runner stops it on teardown. |
| `isParallel` | `false` | Advanced: with several servers declared, the runner waits for the maximum of their `startupTimeout`s. |
| `isReloading` | `false` | Advanced: after the start it sleeps 2 s and then waits the remaining startup time (reload scenarios). |
| `shutdownOnly` | `false` | Declared but not used by the current runner logic — do not rely on it. |

`@BootableExtensions` (plural) stacks several `@BootableExtension` configurations on one class — a second server is
then a second annotation with a different `portOffset` / `managementPort` (the `jaxrs-client` example runs two servers
from one bootable JAR this way).

## The `WildFlyCli` API

`WildFlyCli` wraps the embedded WildFly CLI client in a session connected to the management interface of a running
server. The commands are the very same the `jboss-cli` console accepts: `deploy target/myapp.war`,
`:read-attribute(name=server-state)`, `ls /deployment`, `...:read-resource(include-runtime=true)`, batch mode with
`batch` / `run-batch`.

**Injected into test methods** — the JUnit runner is a parameter resolver for `WildFlyCli` only:

```java
@Test
void deployThroughTheCli(WildFlyCli cli) {
    assertTrue(cli.execute(":read-attribute(name=server-state)").contains("running"));
    cli.execute("deploy target/myapp.war");
}
```

- The session does not outlive the test method that received it — the runner closes it after every method and the
  next method gets a fresh one.
- Injection works when the class describes **exactly one server** (one distinct `managementPort`); a multi-server
  class fails the injection with a message that says so — such a test opens its own sessions instead.
- The injected parameter belongs to the *methods*: `@BeforeAll` / `@AfterAll` static methods open their own session
  with `new WildFlyCli(MANAGEMENT_PORT)`.

**API behaviour:**

- `execute(String)` returns everything the command printed as a `String`; output never leaks into the test log.
- State carries over between calls, like the console: a session keeps its node (`cd /deployment`), its batch and its
  variables between calls.
- A failing command throws a `WildFlyCliException` — the only exception type a test sees from the CLI — with the
  output produced so far in the message.
- Interactive commands (a `y/n` prompt) throw instead of blocking (the session runs with error-on-interact).
- `context()` exposes the embedded context for everything the API does not cover: raw operations (`buildRequest`,
  `execute`), batch managers, variables.

**Own sessions** — `WildFlyCli` is `AutoCloseable`:

```java
try (final var cli = new WildFlyCli(9990)) {                              // localhost
    cli.execute(":read-attribute(name=server-state)");
}
try (final var cli = new WildFlyCli("wildfly.acme.org", 9990, "admin", "secret".toCharArray())) {  // remote + credentials
    cli.execute("deploy target/myapp.war");
}
```

Deploying at start-up needs no CLI at all: `@BootableExtension(deployment = "target/myapp.war")` passes the archive
to the bootable JAR as its `--deployment=` argument.

## Running a bootable JAR outside JUnit

The JUnit runner is a convenience around `BootableRunner` — a build step, a script or a non-JUnit harness drives the
bootable JAR with its two public methods and a `BootableJarConfig` (a builder whose setters mirror the annotation
attributes):

```java
final var config = BootableJarConfig.builder()
        .bootableJar("target/my-app-bootable.jar")
        .installDir("target/bootable-install")
        .managementPort(9990)
        .startupTimeout(90)
        .shutdownTimeout(5)
        .build();

final var runner = new BootableRunner();
final var context = runner.startServer(ServerType.STANDALONE, config);
try {
    // context.process() the server process, context.jbossHome() the unpacked install directory,
    // context.commandBuilder() the launch command
} finally {
    runner.shutdown(config);
}
```

`BootableJarConfig` has two knobs the annotation does not carry: `cleanInstallDirBeforeStart` (default `true` — the
install directory is deleted before the unpack, so a stale server never survives a change of layers) and
`waitRemainingStartupTime` (default `true` — the start returns only after `startupTimeout` even when the server came
up early).

## Server reuse between test classes

Two test classes that declare the same `bootableJar`, `installDir` and `managementPort` share one server: the second
class reuses the still-running server instead of starting a new one. Set `skipShutdown = true` on the first class to
keep the server alive on purpose, and let the last class shut it down normally.

What happens when a server is *already* running on the management port: by default the runner fails the test;
`continueIfStarted = true` attaches to the running server instead; `shutdownIfStarted = true` shuts a leftover server
down before the runner starts its own.

The runner streams the server console into the test output, so a failing boot is diagnosable from the test log alone.
When the console is not enough, `debugPort = 5005` starts the server JVM with a remote debugger attached
(suspend = false).

## Rebuilding a stale bootable JAR

On request only — `@BootableExtension(rebuild = true)` for one class, or `-Dbootable.rebuild=true` for every server of
the JVM (failsafe `argLine`, IDE run configuration). The check runs once per JAR per JVM: the JAR is stale when it
does not exist or when the module `pom.xml` or anything under `src/main` is newer than the JAR — the situation of an
IDE test run or a `-pl` invocation without `-am` against a stale `target/` (a full `mvn verify` reactor run can never
be stale). A stale JAR triggers a forked `mvn package -DskipTests` in the module directory of the JAR (`./mvnw` of the
module when the PATH has no `mvn`); the child carries `bootable.rebuild.inProgress=true` against recursion. A JAR
outside a Maven module is skipped with a warning; a failing rebuild fails the test with the tail of the build output.
Tuning: `-Dbootable.rebuild.executable=mvnd` overrides the Maven command, `-Dbootable.rebuild.timeout=<s>` the seconds
the test waits (default `600`). `BootableJarConfig` carries the same flag (`.rebuild(true)`) for non-JUnit drivers.
The forked build resolves the sibling modules from the local repository: after a version bump run `mvn install` once,
or the rebuild fails with Maven's dependency-resolution error (carried into the test failure message).

## Test-resource configuration (the `test.bootable.*` keys)

`TestBootableCdiExtension` collects the configuration it passes to every `start(Properties)` from:

1. the **system properties of the server JVM**, under their own names — what
   `@BootableExtension(jvmArgs = "-Dtest.bootable.ldap.port=1636")` sets;
2. the same properties once more with the `test.bootable.` prefix **stripped**, so an extension reads `ldap.port` for
   `-Dtest.bootable.ldap.port`;
3. the properties of the file named by `test.bootable.config.file`, if any — file properties **win**.

`-Dtest.bootable.marker.file=target/server-lifecycle.txt` makes every resource append its lifecycle lines to that
file — it survives the server, which removes its install directory (`server.log` included) when its JVM exits. Grep
the server console for `[TestBootableCdiExtension]` to see the start order and any start failure.

## Troubleshooting

- **The server does not come up.** Raise `startupTimeout`; the first boot unpacks the install directory. Check the
  streamed server console for the cause; `debugPort = 5005` when the console is not enough.
- **A resource did not start.** Look for `[TestBootableCdiExtension]` lines in the server console: the start-up log
  line lists the extensions in start order, a failing `start()` is logged with the bean identifier.
- **You cannot see the stop.** The server removes its log files on shutdown; set
  `-Dtest.bootable.marker.file=target/lifecycle.txt` and read that file from the test.
- **Ports collide.** Leave the library port properties unset (or `0`) and read the actual port from the injected bean
  / the marker file instead of fixing ports.
- **A `WildFlyCli` parameter cannot be injected.** The injection only works when the test class describes exactly one
  server; a multi-server class opens its own sessions with `new WildFlyCli(host, port)`.
- **A CLI command fails.** The `WildFlyCliException` message carries the output the command produced before it failed;
  check that the node the command runs on matches — a session keeps its node between calls.
- **Parallel builds clash.** Everything the resources bind is either picked by the operating system (`0`) or lives in
  the per-build `installDir`; a fixed `managementPort` or a fixed library port is the usual cause of two builds
  interfering.