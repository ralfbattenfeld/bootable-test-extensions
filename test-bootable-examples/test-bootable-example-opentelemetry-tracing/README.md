# Example: opentelemetry-tracing on a bootable JAR with an in-process OTLP collector

The [WildFly quickstart `opentelemetry-tracing`](https://github.com/wildfly/quickstart/tree/main/opentelemetry-tracing)
- a Jakarta REST application whose endpoints are traced, the explicit ones with an injected
`io.opentelemetry.api.trace.Tracer` - as a single `mvn verify`: no Docker collector, no managed server, no manual
CLI step.

## The modules

| Module | Content |
| --- | --- |
| `opentelemetry-tracing` | The quickstart application, sources unchanged: the JAX-RS application, the traced resource, the bean that records the two explicit spans, the WAR of the quickstart. |
| `opentelemetry-tracing-harness` | The bootable JAR harness, the integration test `OpenTelemetryTracingIT`, the in-process OTLP collector it runs in its own JVM and the quickstart's `configure-opentelemetry.cli`, copied unchanged. |

## How the manual steps of the quickstart map to the test

The quickstart reaches its traced state by hand: a Docker collector container (`otel/opentelemetry-collector`, the
`docker-compose.yaml` of the quickstart) listening on the OTLP gRPC port 4317, a live WildFly server and
`configure-opentelemetry.cli` against it. The example replaces those steps one for one:

1. **The collector** — `InProcessOtlpCollector` is a gRPC server speaking the OTLP protocol the Docker container
   speaks, in the JVM of the test and on the very port the script hardcodes — 4317, the port that must be free
   instead of the one the Docker container would occupy. The opentelemetry subsystem of the server exports to it
   exactly as it would to the container; the test reads the received spans back instead of a human reading the
   collector's output. (The metrics and logs services of the collector accept what the subsystem exports besides
   the spans and drop them.)
2. **The server configuration** — the quickstart's `configure-opentelemetry.cli`, copied into the harness module
   unchanged, is baked into the bootable JAR by the `wildfly-maven-plugin` in the package phase — the same
   `packaging-scripts` mechanism the quickstart itself uses — so the bootable JAR carries the exporter configuration
   (endpoint `localhost:4317`, `otlp` exporter, always-on sampler, batch size) from the first startup on. The
   endpoint attribute is not hot-updatable on a running server, which is why the configuration belongs into the
   package phase rather than into a CLI session of the test. The galleon layers of the bootable JAR (`cdi`, `jaxrs`,
   `deployment-scanner`, `management`, `opentelemetry`) provision what the guarded block of the script adds: the
   OpenTelemetry extension and subsystem, so that block stays a no-op. The test then deploys the quickstart WAR
   with `cli.execute("deploy ...")`.
3. **The verification** — the quickstart's own IT checks (the HTTP status of every endpoint, the response bodies)
   plus what the quickstart leaves to the collector: the integration test waits for the spans to arrive — the span
   the server's instrumentation records for `/implicit-trace`, and the two the bean records by hand
   (`prepare-hello`, `process-hello`) for `/explicit-trace`.

## Run it

```bash
mvn clean verify -pl test-bootable-examples/test-bootable-example-opentelemetry-tracing -am
```

or, from this directory:

```bash
mvn clean verify
```

The harness module provisions a WildFly server, packages it into
`opentelemetry-tracing-harness/target/opentelemetry-tracing-harness-bootable.jar`, starts it on the management port
9990 and the HTTP port 8080, and runs the integration test against it. Ports 8080, 9990 and 4317 must be free —
4317 is the OTLP port of the quickstart, the one the Docker collector would occupy; a collector already running on
it (the Docker one of the quickstart, for instance) blocks the start of the in-process one.