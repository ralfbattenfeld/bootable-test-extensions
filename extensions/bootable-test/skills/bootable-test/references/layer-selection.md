# Choosing the Galleon layers

The bootable JAR is provisioned from `org.wildfly:wildfly-galleon-pack` (42.0.0.Final as of this writing; the Jakarta
EE layers come from `wildfly-ee-galleon-pack`, which the pack carries) with the layers listed in the
`wildfly-maven-plugin` configuration. Layer selection is the only judgment-heavy decision of the recipe — everything
else is mechanical. The layer names below are exactly the `<enabled>` values, verified against the
`wildfly-galleon-pack:42.0.0.Final` feature packs.

## Rules

1. **`management` is always required.** Without the HTTP management interface on port 9990 the server has no
   management endpoint: the extension cannot verify startup and cannot do its graceful `:shutdown`.
2. **Enable the minimal set.** Galleon resolves the dependencies of a layer transitively — the layers pull in what
   they depend on themselves; never add the full stack.
3. **Comment every `<enabled>` element** with the part of the application that needs the layer — the convention of
   all examples in the upstream repository.
4. When the application's manual steps include CLI configuration (connection factories, defaults, socket bindings),
   the layers replace what they can (subsystems, connectors) and the test replays the rest through `WildFlyCli`
   before the deploy.

## Common concerns — what the application uses → layers to enable

| What the application uses | Layers to enable |
| --- | --- |
| A servlet, a static web application | `web-server` (add `undertow-https` for HTTPS, `undertow-load-balancer` for an Undertow load balancer) |
| Hot deployment through the deployments directory | `deployment-scanner` |
| Enterprise beans, including `@Singleton` and timer services | `ejb` (add `ejb-local-cache`, `ejb-dist-cache`, `ejb-http-invoker`, `ejb-lite` as needed) |
| Contexts and Dependency Injection | `cdi` (the web and REST stacks pull it in themselves; enable it explicitly when nothing else does) |
| Cluster-wide singleton services | `singleton-local` (the local election of a single node) or `singleton-ha` (the cluster) |
| JMS queues and topics | `messaging-activemq` plus `embedded-activemq` for a broker inside the server, or `remote-activemq` for an external broker; `jms-activemq` for the Jakarta Messaging API on top of the subsystem |
| JPA / Hibernate with a datasource | `jpa` plus `datasources` (`h2-datasource`, `h2-default-datasource`, `h2-driver` for an H2 database); `jpa-distributed` for a distributed second level cache |
| Jakarta RESTful Web Services | `jaxrs`, or `jaxrs-server` for the REST + CDI + JPA + datasource stack |
| JSON | `jsonp` (JSON Processing), `jsonb` (JSON Binding) |
| SOAP web services | `webservices` |
| Security | `elytron` (most stacks pull it in), `ee-security`, `elytron-oidc-client`, `security-manager` |
| Clustering and high availability | `singleton-ha`, `jgroups-aws`, `discovery`, `web-clustering`, `ejb-dist-cache`, `infinispan` |
| Tracing and observability | `opentelemetry`, `observability`, `metrics`, `micrometer`, `jdr` |
| Health checks | `health`, `microprofile-health` for the MicroProfile form |
| The management interface | `management` (always, see above); `web-console` for the HAL web console on the management interface |
| Jakarta Batch | `batch-jberet` |
| Jakarta Data | `jakarta-data` |
| Jakarta Faces, Jakarta MVC | `jsf`, `mvc-krazo` |
| Jakarta Mail | `mail` |
| Jakarta Connectors resource adapters | `resource-adapters` |
| Legacy MBean deployments (SAR, jboss-beans.xml) | `sar`, `pojo` |
| MicroProfile | `microprofile-platform` for the whole platform, or the individual `microprofile-*` layers |

When the feature you need is not in the table, look it up in the full alphabetical list below. If a subsystem is
missing from the feature pack entirely, it cannot be provisioned; the application's manual configuration steps are
then replayed through the CLI instead.

## Proven layer sets (the five migrated quickstarts of the upstream repository)

Verified against the harness POMs of the examples:

| Example | Layers | Why |
| --- | --- | --- |
| `ha-singleton-deployment` | `ejb`, `singleton-local`, `web-server`, `deployment-scanner`, `management` | `@Startup @Singleton` with a timer elected by the singleton subsystem; no CLI script — the layers are the whole configuration |
| `remote-helloworld-mdb` | `cdi`, `web-server`, `deployment-scanner`, `management`, `ejb`, `messaging-activemq`, `remote-activemq` | MDBs consume from an *external* Artemis broker (test-resource library in the test JVM, port 61616); `remote-activemq` provides the outbound connector; the remaining CLI steps are replayed |
| `opentelemetry-tracing` | `cdi`, `jaxrs`, `deployment-scanner`, `management`, `opentelemetry` | Traced REST endpoints; the OTLP collector is an in-process gRPC server the test starts in its own JVM |
| `jaxrs-client` | `cdi`, `web-server`, `jaxrs`, `deployment-scanner`, `management` | A Jakarta REST contact resource, driven against two servers from one bootable JAR (`portOffset`) |
| `messaging-clustering-singleton` | `cdi`, `web-server`, `deployment-scanner`, `management`, `ejb`, `singleton-local`, `messaging-activemq`, `remote-activemq` | Topic MDB consumed as a clustered singleton through the delivery group; broker external (test JVM) |

A minimal baseline that covers most servlet/EJB applications: `cdi`, `web-server`, `deployment-scanner`,
`management`, `ejb` — add subsystem layers (JMS, JPA, JAX-RS, ...) only for what the application actually uses.

## All layers (alphabetical, verified against wildfly-galleon-pack 42.0.0.Final)

The `internal-*` layers belong to the provisioning itself and are not meant to be enabled by an application.

| Layer | What it provides |
| --- | --- |
| `base-server` | The base of a provisioned server: the core infrastructure every other layer builds on; pulled in transitively. |
| `batch-jberet` | Support for Jakarta Batch (JBoss jberet). |
| `bean-validation` | Support for Jakarta Bean Validation. |
| `cdi` | Support for Jakarta Contexts and Dependency Injection. |
| `cloud-profile` | The base server for cloud deployments. |
| `cloud-server` | An extension of `jaxrs-server` to address common cloud requirements. |
| `core-management` | The core management infrastructure of the server. |
| `core-server` | The core server layer: the base infrastructure of a Jakarta EE Core Profile server. |
| `core-tools` | Support for the `jboss-cli`, `add-user` and `elytron-tool` launch scripts and configuration files. |
| `datasources` | Support for the JDBC datasources and JCA subsystems. |
| `datasources-web-server` | A servlet container with support for datasources. |
| `deployment-scanner` | Scans the deployments directory and deploys / undeploys the archives dropped into it. |
| `discovery` | The discovery subsystem: finds the other members of an HA cluster. |
| `ee` | The `ee` subsystem: the Jakarta EE integration layer (annotations, resource adapters, default datasource). |
| `ee-concurrency` | Support for Jakarta Concurrency. |
| `ee-core-profile-server` | A Jakarta EE Core Profile server. |
| `ee-integration` | The Jakarta EE integration the `ee` subsystem is built on (deployment annotations, JCA). |
| `ee-security` | Support for EE Security. |
| `ejb` | Support for Jakarta Enterprise Beans, excluding the IIOP protocol. |
| `ejb-dist-cache` | Infinispan-based distributed cache for stateful session beans. |
| `ejb-http-invoker` | Support for invoking Jakarta Enterprise Beans over HTTP. |
| `ejb-lite` | Support for Jakarta Enterprise Beans Lite. |
| `ejb-local-cache` | Infinispan-based local cache for stateful session beans. |
| `elytron` | Support for the Elytron security subsystem (authentication, authorization, TLS). |
| `elytron-oidc-client` | Support for securing deployments with OIDC. |
| `embedded-activemq` | Support for an embedded Apache Artemis Jakarta Messaging broker. |
| `git-history` | Records the git history of the deployments in the management model. |
| `h2-datasource` | Support for an H2 datasource. |
| `h2-default-datasource` | Support for an H2 datasource set as the `ee` subsystem default datasource. |
| `h2-driver` | Support for the H2 JDBC driver. |
| `health` | Support for runtime health checks. |
| `hibernate-search` | Support for Hibernate Search. |
| `iiop-openjdk` | Support for IIOP. |
| `infinispan` | Support for the Infinispan cache subsystem. |
| `internal-standalone-full-profile` | Internal layer of the provisioning; do not enable. |
| `internal-standalone-profile` | Internal layer of the provisioning; do not enable. |
| `io` | Support for the `io` subsystem (IO task workers and buffer pools). |
| `jakarta-data` | Support for Jakarta Data. |
| `jaxrs` | Support for Jakarta RESTful Web Services, with optional `ee-concurrency` and `deployment-scanner` layers. |
| `jaxrs-core` | Support for Jakarta RESTful Web Services. |
| `jaxrs-server` | An extension of `datasources-web-server` with support for Jakarta RESTful Web Services, CDI and JPA. |
| `jdr` | Support for the JBoss Diagnostic Reporting (JDR) subsystem. |
| `jgroups-aws` | The JGroups AWS transport: S3-based cluster discovery on AWS. |
| `jms-activemq` | The Jakarta Messaging API on top of the `messaging-activemq` subsystem. |
| `jmx` | Support for the JMX subsystem. |
| `jmx-remoting` | Support for JMX over remoting. |
| `jpa` | Support for JPA (using the latest WildFly supported Hibernate release). |
| `jpa-distributed` | Support for JPA with a distributed second level cache. |
| `jsf` | Support for Jakarta Faces. |
| `jsonb` | Support for JSON Binding (Jakarta JSON Binding API and implementation modules). |
| `jsonp` | Support for JSON Processing (Jakarta JSON Processing API and implementation modules). |
| `logging` | The logging subsystem: the log handlers, formats and categories of the server. |
| `mail` | Support for Jakarta Mail. |
| `management` | The management interface of the server: the core management infrastructure and the HTTP interface (port 9990). |
| `messaging-activemq` | The `messaging-activemq` subsystem: the Jakarta Messaging broker infrastructure of the server. |
| `metrics` | Support for base server metrics in Prometheus format. |
| `micrometer` | Support for Micrometer. |
| `microprofile-config` | Support for MicroProfile Config. |
| `microprofile-fault-tolerance` | Support for MicroProfile Fault Tolerance. |
| `microprofile-health` | Support for MicroProfile Health. |
| `microprofile-jwt` | Support for MicroProfile JWT. |
| `microprofile-lra-coordinator` | Support for acting as the coordinator of MicroProfile LRA long-running actions. |
| `microprofile-lra-participant` | Support for acting as a participant in MicroProfile LRA long-running actions. |
| `microprofile-openapi` | Support for MicroProfile OpenAPI. |
| `microprofile-platform` | Support for the available MicroProfile platform specifications. |
| `microprofile-reactive-messaging` | Support for MicroProfile Reactive Messaging. |
| `microprofile-reactive-messaging-amqp` | Support for the MicroProfile Reactive Messaging AMQP connector. |
| `microprofile-reactive-messaging-kafka` | Support for the MicroProfile Reactive Messaging Kafka connector. |
| `microprofile-reactive-streams-operators` | Support for MicroProfile Reactive Streams Operators. |
| `microprofile-rest-client` | Support for the MicroProfile REST client. |
| `microprofile-telemetry` | Support for MicroProfile Telemetry. |
| `mod_cluster` | Support for the mod_cluster subsystem. |
| `mvc-krazo` | Support for Jakarta MVC. |
| `naming` | Support for JNDI. |
| `observability` | Aggregation of multiple monitoring functionalities. |
| `opentelemetry` | Support for OpenTelemetry. |
| `pojo` | Support for the POJO deployer: archives carrying `jboss-beans.xml` MBean descriptors. |
| `remote-activemq` | Support for connections to a remote Apache Artemis Jakarta Messaging broker. |
| `remoting` | Support for the remoting subsystem (the remoting connectors of the server). |
| `request-controller` | Support for the request controller subsystem (request filters). |
| `resource-adapters` | Support for deployment of Jakarta Connectors resource adapters. |
| `sar` | Support for SAR archives to deploy MBeans. |
| `security-manager` | Support for running with the Java security manager enabled. |
| `servlet` | The servlet container: Jakarta Servlet support on Undertow. |
| `singleton-ha` | Support for WildFly singleton HA. |
| `singleton-local` | Support for WildFly singleton: the local election policy of a single node. |
| `transactions` | Support for the transactions subsystem (the JTA transaction manager). |
| `undertow` | Support for the Undertow web server (the core HTTP layer). |
| `undertow-https` | Support for securing web access with HTTPS. |
| `undertow-load-balancer` | Support for Undertow configured as a load balancer. |
| `web-clustering` | Support for distributable web applications: a non-local Infinispan-based container web cache for data session handling, suitable for clustering environments. |
| `web-console` | Support for loading the HAL web console from the `/console` context on the HTTP management interface. |
| `web-passivation` | Support for distributable web applications: a local Infinispan-based container web cache for data session handling, suitable for single node environments. |
| `web-server` | The servlet container with the HTTP connectors: the web layer of a full Jakarta EE server. |
| `webservices` | Support for Jakarta XML Web Services. |

## Verifying the list against a new WildFly version

When `version.wildfly` moves to a new release, re-check the layer list the same way the cheat sheet was built — the
layer specifications of the feature packs the build resolves:

```bash
# the Jakarta EE layers
unzip -Z1 ~/.m2/repository/org/wildfly/wildfly-ee-galleon-pack/<version>/wildfly-ee-galleon-pack-<version>.zip 'layers/*'
# the MicroProfile / observability / MVC layers
unzip -Z1 ~/.m2/repository/org/wildfly/wildfly-galleon-pack/<version>/wildfly-galleon-pack-<version>.zip 'layers/*'
```

Each `layers/<group>/<layer>/layer-spec.xml` entry is one layer; the `org.wildfly.description` property of the file
carries the official description of the layer.