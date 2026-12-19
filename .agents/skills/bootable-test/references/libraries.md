# Test resource libraries

The 13 ready-made test resources of `test-bootable-extension-libraries`. Each library module is a plain JAR whose
`@ApplicationScoped` bean implements `ITestBootableExtension` (`start(Properties)` / `stop()`); what a bean starts
runs in the JVM that carries the library — the server JVM (mode A) or the test JVM (mode B), see below.

All configuration keys carry the `test.bootable.` prefix when set as system properties
(`@BootableExtension(jvmArgs = "-Dtest.bootable.<lib>.<key>=...")`); the bean receives them once with the prefix and
once without. A properties file can be named with `-Dtest.bootable.config.file=<path>`; its values win. All ports
default to `0` — the operating system picks a free one — and every bean reports the endpoint it bound, so read the
actual port back instead of fixing ports (a fixed port collides as soon as two builds run in parallel).

Every bean appends lifecycle lines to the marker file named by `test.bootable.marker.file` — the marker file is what
proves the `stop()` of a shutdown happened, because the bootable JAR removes its install directory (and `server.log`
with it) when its JVM exits.

## The three wiring modes

**Mode A — resource in the server JVM** (the default for a deployment that uses it). The library and
`test-bootable-extension-cdi` are dependencies *of the application deployment*; `TestBootableCdiExtension` starts
every `ITestBootableExtension` bean when the deployment is validated (order: sorted by bean identifier) and stops
them on shutdown in reverse order; a failing `start()` is logged and does not take the deployment down. The test
configures the endpoint through `jvmArgs` and asserts through the application's own surface (HTTP, log, management
model) or through the marker file:

```java
@BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT,
        startupTimeout = 90,
        jvmArgs = "-Dtest.bootable.ldap.port=1636 -Dtest.bootable.ldap.baseDn=dc=acme "
                + "-Dtest.bootable.marker.file=target/server-lifecycle.txt")
```

**Mode B — resource in the test JVM.** The harness test constructs the extension itself; the server then connects to
it as an external service (this is how the `remote-helloworld-mdb` example runs its quickstart against a broker the
quickstart's CLI script hardcodes on port 61616), or the test drives the resource with the bean's client API:

```java
private static ArtemisTestBootableExtension artemis;

@BeforeAll
static void startBroker() throws Exception {
    artemis = new ArtemisTestBootableExtension();
    final var properties = new Properties();
    // the bean reads its keys without the test.bootable. prefix: "artemis.port", "artemis.queues", ...
    properties.setProperty(ArtemisTestBootableExtension.PORT_PROPERTY, "61616");   // the port the application's CLI script hardcodes
    properties.setProperty(ArtemisTestBootableExtension.QUEUES_PROPERTY, "HelloWorldQueue");
    artemis.start(properties);
}

@AfterAll
static void stopBroker() {
    artemis.stop();
}
```

(The bean needs `test-bootable-extension-core` + the library on the *test* classpath in this mode — which the harness
already has, since it depends on both.)

**Mode C — resource injected by a CDI container** (Weld SE / TomEE OpenEJB). The library's own tests exercise the bean
inside a container (`@Inject ArtemisTestBootableExtension artemis;` in a `WeldCdiExtension*IT`); relevant only when
the code under test is a plain CDI application without WildFly.

A custom resource: implement `ITestBootableExtension`, make it a bean (`@ApplicationScoped`), mode A picks it up.

## At a glance

| Artifact | Starts | Marker lines |
| --- | --- | --- |
| `test-bootable-library-activemq` | Embedded Apache ActiveMQ 6 broker, TCP transport connector | `TEST-BOOTABLE-ACTIVEMQ-STARTED` / `-STOPPED` |
| `test-bootable-library-artemis` | Embedded Apache Artemis broker (2.57.x), Netty acceptor, non-persistent | `TEST-BOOTABLE-ARTEMIS-STARTED` / `-STOPPED` |
| `test-bootable-library-derby` | Apache Derby behind its DRDA network server (`NetworkServerControl`) | `TEST-BOOTABLE-DERBY-STARTED` / `-STOPPED` |
| `test-bootable-library-h2` | H2 database engine with a real TCP server | `TEST-BOOTABLE-H2-STARTED` / `-STOPPED` |
| `test-bootable-library-kafka` | Single-node Kafka broker in KRaft mode, no ZooKeeper | `TEST-BOOTABLE-KAFKA-STARTED` / `-STOPPED` |
| `test-bootable-library-kafka-toxiproxy` | ToxiProxy in front of the Kafka broker (chaos testing) | `TEST-BOOTABLE-KAFKA-TOXIPROXY-STARTED` / `-STOPPED` |
| `test-bootable-library-ldap` | In-memory UnboundID directory server | `TEST-BOOTABLE-LDAP-STARTED` / `-STOPPED` |
| `test-bootable-library-mongo` | Real mongod binary, downloaded and run by de.flapdoodle.embed.mongo | `TEST-BOOTABLE-MONGO-STARTED` / `-STOPPED` |
| `test-bootable-library-mockwebserver` | OkHttp MockWebServer: queued responses, recorded requests | `TEST-BOOTABLE-MOCKWEBSERVER-STARTED` / `-STOPPED` |
| `test-bootable-library-oauth2` | Mock OAuth2 / OIDC provider (Jetty + Nimbus JOSE + JWT) | `TEST-BOOTABLE-OAUTH2-STARTED` / `-STOPPED` |
| `test-bootable-library-opentelemetry` | In-memory telemetry pipeline recording the spans of the deployment | `TEST-BOOTABLE-OPENTELEMETRY-STARTED` / `-STOPPED` |
| `test-bootable-library-redis` | Redis-protocol server (jedis-mock, RESP on a ServerSocket) | `TEST-BOOTABLE-REDIS-STARTED` / `-STOPPED` |
| `test-bootable-library-wiremock` | WireMock stub server (3.10.x, on Jetty) | `TEST-BOOTABLE-WIREMOCK-STARTED` / `-STOPPED` |

`test-bootable-library-mockwebserver` and `test-bootable-library-opentelemetry` are **not managed by the BOM** —
declare a `<version>` for them until the next release adds them.

## Per-library details

All dependency snippets are `<dependency><groupId>io.github.ralfbattenfeld</groupId><artifactId>...</artifactId></dependency>`;
property keys below carry the `test.bootable.` prefix.

### ActiveMQ broker (JMS)

Embedded Apache ActiveMQ 6 broker with a TCP transport connector.

| Property | Meaning |
| --- | --- |
| `activemq.port` | Port of the transport connector; `0` picks one, read back with `getListenPort()` |
| `activemq.address` | Host of the connector and of the reported broker URL; `127.0.0.1` by default |
| `activemq.name` | Broker name; `test-bootable-activemq` by default |
| `activemq.queues` / `activemq.topics` | Names separated by `,`, bound on start |

Bean API: `brokerUrl()` (`tcp://127.0.0.1:<port>`), `connectionFactory()`, started `connection()`, one-liners
`send(queue, body)` / `publish(topic, body)` / `receive(queue, timeoutMillis)`.

### Artemis broker (JMS)

Embedded Apache Artemis broker (2.57.x), Netty acceptor, **non-persistent** (no journal, no data directory).
`artemis.queues` / `artemis.topics` are bound on start (`ANYCAST` / `MULTICAST`).

| Property | Meaning |
| --- | --- |
| `artemis.port` | Acceptor port; `0` picks one, read back with `getListenPort()` |
| `artemis.address` | `127.0.0.1` by default |
| `artemis.name` | `test-bootable-artemis` by default |
| `artemis.queues` / `artemis.topics` | Names separated by `,`, bound on start |

Bean API: `brokerUrl()`, `connectionFactory()`, `connection()`, `send` / `publish` / `receive`, plus the broker
itself — `broker()` (the `ActiveMQServer`, e.g. a `bindingQuery` that waits for a topic subscription),
`getBrokerName()`, `getQueues()`, `getTopics()`.

Topic race: a message published to a topic **before** the consumer's subscription exists on the broker is dropped
forever — wait for the subscription (e.g. `bindingQuery`) or republish while consumption has not completed.

### Apache Derby database

Real `NetworkServerControl` in the server JVM, DRDA network URL, `derby.initSql` applied before `start()` returns.

| Property | Meaning |
| --- | --- |
| `derby.port` | `0` picks a free one; read back with `getListenPort()` |
| `derby.address` | `127.0.0.1` by default |
| `derby.databasesDir` | `target/derby` by default |
| `derby.database` | `test-bootable` by default |
| `derby.user` / `derby.password` | `app` / `app` by default |
| `derby.initSql` | Statements separated by `;`, executed on start |

Bean API: `connect()` (network URL, configured user), `jdbcUrl()`, `serverUrl()`, `getListenPort()`,
`getDatabaseDir()`. Note: Derby takes one row per `INSERT` (unlike H2).

### H2 database

H2 engine with a real TCP server; any JDBC client (including a connection pool of the deployment) reaches it over
the network URL.

| Property | Meaning |
| --- | --- |
| `h2.port` | `0` picks one |
| `h2.address` | `127.0.0.1` by default |
| `h2.baseDir` | `target/h2` by default |
| `h2.database` | `test-bootable` by default |
| `h2.user` / `h2.password` | `sa` / `sa` by default |
| `h2.initSql` | Statements separated by `;`, executed on start |
| `h2.ifNotExists` | Only create when it does not exist yet |

Bean API: `jdbcUrl()`, `tcpUrl()`, `embeddedUrl()`, `getListenPort()`, `getBaseDir()`, `server()`, `connect()`.

### Kafka broker (KRaft)

Single-node Kafka broker, KRaft mode, no ZooKeeper; in-process composable broker, formats its own storage on first
start.

| Property | Meaning |
| --- | --- |
| `kafka.port` | Client port; `0` picks one |
| `kafka.controllerPort` | Controller (Raft) port |
| `kafka.address` | Host of both listeners and of the reported bootstrap servers |
| `kafka.nodeId` / `kafka.clusterId` | Node / cluster ids |
| `kafka.baseDir` | Log directories of the node |
| `kafka.topics` | Topic names separated by `,`, created and led on start |
| `kafka.autoCreateTopics` | `true` by default |
| `kafka.brokerConfig` | Additional broker settings as `key=value;` pairs |
| `kafka.configFile` | A broker properties file to read settings from |

Bean API: `bootstrapServers()`, `url()`, `controllerUrl()`, `producer()`, `consumer(groupId, topics...)`, `admin()`,
`clientProperties()` / `producerProperties()` / `consumerProperties(groupId)`, `broker()`, `getTopics()`,
`getListenPort()`, `getLogsDir()`, `getClusterId()`.

### Kafka chaos proxy (ToxiProxy)

A ToxiProxy in front of the broker of the deployment (the `KafkaTestBootableExtension` bean of the same deployment is
the upstream, or an explicit `toxiproxy.upstream`). Driven through `eu.rekawek.toxiproxy:toxiproxy-java`; with
`toxiproxy.executable` set, the extension starts/stops a `toxiproxy-server` binary. **These keys carry no
`test.bootable.` prefix of their own** (they arrive under their own names and with the prefix stripped, like every
other key of the project).

| Property | Meaning |
| --- | --- |
| `toxiproxy.host` / `toxiproxy.port` | ToxiProxy server API; `127.0.0.1:8474` by default |
| `toxiproxy.executable` | Optional path of a `toxiproxy-server` binary to start/stop |
| `toxiproxy.proxyName` | `kafka` by default; an existing proxy of that name is reused, not replaced |
| `toxiproxy.upstream` | Explicit `host:port` upstream; otherwise the Kafka bean's endpoint |
| `toxiproxy.listenHost` / `toxiproxy.listenPort` | Proxy listen endpoint; `0` picks a port |

Bean API: `bootstrapServers()` (the proxy endpoint), `proxy()`, `getProxyName()`, `producer()`, `consumer(...)`,
`admin()`, the property maps. Toxics: `proxy().toxics().latency("slow", ToxicDirection.DOWNSTREAM, 500)`,
`proxy().disable()` / `enable()`.

Data plane only flows through the proxy when the broker advertises its endpoint — pair a fixed
`toxiproxy.listenPort` with an `advertised.listeners` on that port:

```
-Dtest.bootable.kafka.port=19092
-Dtest.bootable.kafka.brokerConfig=advertised.listeners=PLAINTEXT://127.0.0.1:19093
-Dtest.bootable.toxiproxy.listenPort=19093
```

With that pairing the Kafka extension starts **no** fixture topics (its admin client would follow the advertised
endpoint to a port nothing listens on yet) — create topics through the proxy instead.

### LDAP directory

In-memory UnboundID `InMemoryDirectoryServer` on a real port, LDIF loaded on start.

| Property | Meaning |
| --- | --- |
| `ldap.port` | `0` picks one |
| `ldap.baseDn` | Base DN of the directory |
| `ldap.bindDn` / `ldap.bindPassword` | Bind credentials of the tests |
| `ldap.ldif` | LDIF file loaded on start |

Bean API: `url()` (`ldap://<host>:<port>`), `getListenPort()`, `getListenAddress()`, `getBaseDn()`,
`directoryServer()` (e.g. `add()` / `addEntries()`), `connect()` (an `LDAPConnection` bound as the bind DN — the
caller closes it).

### MongoDB database

de.flapdoodle.embed.mongo 5.x: downloads the mongod binary of `mongo.version` (default `V8_0`, a
`Version.Main` constant name) into a local cache on first start and runs it. Starts **empty**. The library does not
carry the driver — declare `org.mongodb:mongodb-driver-sync` yourself (the BOM manages its version).

| Property | Meaning |
| --- | --- |
| `mongo.port` | `0` picks one; read back with `getListenPort()` |
| `mongo.version` | mongod version constant name, `V8_0` by default |

Bean API: `connectionString()` (`mongodb://localhost:<port>`). Note: mongod 8.0 links against OpenSSL 3 — on a
machine with only newer OpenSSL, make `libssl.so.3` / `libcrypto.so.3` available (`LD_LIBRARY_PATH`) or run the
tests elsewhere.

### MockWebServer HTTP stub

OkHttp MockWebServer in-process. **Unstubbed requests are answered `404`, not waited for** (the extension installs a
fail-fast dispatcher — a deployment lives as long as the server, so an empty queue must not hang the caller).

| Property | Meaning |
| --- | --- |
| `mockwebserver.port` | `0` picks one; read back with `getListenPort()` |

Bean API: `baseUrl()`, `url(path)`, `mockWebServer()`, `enqueue(MockResponse)`, `takeRequest()` (blocks until one
arrived), `getRequestCount()`.

### OAuth2 / OpenID Connect provider

Mock OAuth2 / OIDC provider (Jetty + Nimbus JOSE + JWT, `mock-oauth2-server`): real issuer with discovery and token
endpoints.

| Property | Meaning |
| --- | --- |
| `oauth2.port` | `0` picks one |
| `oauth2.issuerId` | Issuer id; `default` when unset |

Bean API: `issuerUrl()` (the `issuer` claim a deployment validates), `wellKnownUrl()`
(`/.well-known/openid-configuration`), `tokenUrl()` (`/token`), `getIssuerId()`, `oauth2Server()`.

### OpenTelemetry span pipeline

OpenTelemetry testing SDK: `SdkTracerProvider` exporting into an `InMemorySpanExporter` (wrapped in an
`OpenTelemetrySdk`), installed as the **global** OpenTelemetry with a `SimpleSpanProcessor` (a span reaches the
exporter when it ends — read the spans right after the code under test ran). Every span the deployment records
through `GlobalOpenTelemetry` is exported into memory.

| Property | Meaning |
| --- | --- |
| `opentelemetry.service.name` | `service.name` resource attribute; `test-bootable-deployment` by default |

Bean API: `getFinishedSpans()` (`List<SpanData>`), `inMemorySpanExporter()`, `getSpanCount()`, `resetSpans()`,
`isGlobalOpenTelemetryInstalled()`. A run keeps its spans after `stop()` as a snapshot. The global registration
happens once per JVM: a start that finds a global already registered keeps the pipeline it built and reports it is
not the global one.

### Redis server

Embedded Redis server (jedis-mock): RESP protocol on a `ServerSocket` in the JVM; Jedis comes in transitively.
Starts **empty**.

| Property | Meaning |
| --- | --- |
| `redis.port` | `0` picks one; read back with `getListenPort()` |

Bean API: `connectionString()` (`redis://localhost:<port>`), `redisServer()`.

### WireMock HTTP stub

WireMock 3.10.x on Jetty. Starts with **no stubs** — an unstubbed call is answered `404`.

| Property | Meaning |
| --- | --- |
| `wiremock.port` | `0` picks one; read back with `getListenPort()` |

Bean API: `baseUrl()` (`http://localhost:<port>`), `url()`, `wireMockServer()` — the whole WireMock API:
`stubFor(...)`, `verify(...)`, `findRequested(...)`, `resetAll()`.