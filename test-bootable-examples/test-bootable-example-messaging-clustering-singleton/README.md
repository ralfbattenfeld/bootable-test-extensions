# Example: messaging-clustering-singleton on a bootable JAR with an embedded Artemis broker

The [WildFly quickstart `messaging-clustering-singleton`](https://github.com/wildfly/quickstart/tree/main/messaging-clustering-singleton)
- a servlet that sends five messages to a JMS queue or a topic, and message-driven beans that consume them, the topic
one configured as a clustered singleton through the delivery group of its `jboss-ejb3.xml` - as a single `mvn verify`:
no Docker, no managed server, no manual CLI step.

## The modules

| Module | Content |
| --- | --- |
| `messaging-clustering-singleton` | The quickstart application: the servlet, the two MDBs, the `jboss-ejb3.xml` with the clustered-singleton delivery group reference — with the same minimal SpotBugs adjustments the helloworld example made (transient injected fields, no redundant null check). |
| `messaging-clustering-singleton-harness` | The bootable JAR harness and the integration test `MessagingClusteringSingletonIT`. |

## How the manual steps of the quickstart map to the test

The quickstart reaches its state by hand: a WildFly server from the full `standalone.xml` - with the internal Artemis
broker (`server=default`) - and `install-standalone.cli` against it, which sets the cluster password and registers the
mdb delivery group `my-mdb-delivery-group`; two servers then demonstrate that the delivery group lets exactly one of
them consume the messages. The example replaces those steps one for one, with one divergence and one limitation:

1. **The broker** — the integration test starts the embedded Artemis broker of `test-bootable-library-artemis` in the
   JVM of the test and pins its port to 61616 — the port the `remote-activemq` connector of the provisioned server
   points at; it pre-creates `HelloWorldMDBQueue` / `HelloWorldMDBTopic`. The broker runs in the test JVM rather than
   in the server's deployment (and rather than as the internal broker of a `server=default` pod) because the WildFly
   deployment classloader cannot load `sun.misc.Unsafe`, which jctools — the queue library of the broker — needs;
   started inside a deployment, every queue creation would fail.
2. **The server configuration** — the galleon layers of the bootable JAR (`cdi`, `web-server`, `deployment-scanner`,
   `management`, `ejb`, `singleton-local`, `messaging-activemq`, `remote-activemq`) provision what the server already
   carries: the outbound socket binding to localhost:61616 and the `artemis` remote connector, the singleton service
   target the clustered-singleton MDBs of the quickstart need (local to the single node — the non-clustered mode the
   quickstart's README describes), and no internal broker at all. The
   test replays the remaining steps through the injected `WildFlyCli` — the clustered-singleton delivery group
   `my-mdb-delivery-group` (`active=true`), the pooled connection factory `RemoteConnectionFactory` and the two
   defaults (EJB resource adapter, JMS connection factory) — and then deploys the quickstart WAR with
   `cli.execute("deploy ...")`. The `cluster-password` operation of `install-standalone.cli` does not apply: it
   belongs to the `server=default` pod of the internal broker, which the provisioned server does not carry and this
   single-node harness does not need.
3. **The verification** — the quickstart's own `BasicRuntimeIT` checks (the servlet's response lines) plus what the
   quickstart leaves to the server log and the management model: the integration test polls the server log for the MDB
   consumption lines (`Received Message from queue/topic: This is message 5`) and asserts the delivery group is
   registered and active.
4. **The limitation** — the singleton behaviour of a delivery group shows itself across several servers of a cluster:
   exactly one of them consumes the messages. This harness runs one server (with local singletons), so the two-server
   split of the quickstart's own README is out of scope; the test proves the configuration the split rests on.

## Run it

```bash
mvn clean verify -pl test-bootable-examples/test-bootable-example-messaging-clustering-singleton -am
```

or, from this directory:

```bash
mvn clean verify
```

The harness module provisions a WildFly server, packages it into
`messaging-clustering-singleton-harness/target/messaging-clustering-singleton-harness-bootable.jar`, starts it on the
management port 9990 and the HTTP port 8080, and runs the integration test against it. Ports 8080, 9990 and 61616 must
be free.