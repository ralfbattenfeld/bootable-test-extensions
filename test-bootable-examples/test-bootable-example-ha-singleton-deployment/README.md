# Example: ha-singleton-deployment on a bootable JAR with the local singleton election

The [WildFly quickstart `ha-singleton-deployment`](https://github.com/wildfly/quickstart/tree/main/ha-singleton-deployment)
- a `@Startup @Singleton` enterprise bean whose `@ScheduleExpression` timer runs as a cluster-wide singleton service -
as a single `mvn verify`: no Docker cluster, no managed server, no manual CLI step.

## The modules

| Module | Content |
| --- | --- |
| `ha-singleton-deployment` | The quickstart application, sources unchanged: the singleton enterprise bean with its timer and the `singleton-deployment.xml` descriptor, the WAR of the quickstart. |
| `ha-singleton-deployment-harness` | The bootable JAR harness and the integration test `HaSingletonDeploymentIT` that runs the quickstart on it. |

## How the manual steps of the quickstart map to the test

The quickstart reaches its singleton state by hand: a WildFly server whose profile carries the singleton subsystem -
`standalone-ha.xml` on a cluster, `standalone.xml` on a single node, where the singleton is elected by the local
election policy - and the quickstart WAR deployed onto it. The example replaces those steps one for one:

1. **The server** — the bootable JAR provisions the layers the quickstart needs: the EJB container (the singleton bean
   and its timer service), the local singleton subsystem (the singleton election of a single node - the cluster
   election of one node, exactly what the quickstart's standalone run does), the servlet container, the deployment
   scanner and the management interface. The quickstart carries no CLI script of its own; the layers are its
   configuration, so there is nothing to replay through a CLI session of the test.
2. **The deployment** — the unmodified quickstart WAR deploys through `cli.execute("deploy ...")`, the same command
   the jboss-cli console runs; the command blocks until the deployment has started, the singleton bean activated and
   its timer registered with the singleton subsystem.
3. **The verification** — the quickstart's own README checks: the static page answers, the timer logs its run in the
   server log (`SingletonTimer is initializing.` once, `SingletonTimer: Hello World!` every 5 seconds), and the
   primary provider of the singleton deployment is determined through the same CLI operation the README documents -
   `read-resource(include-runtime=true)` on the deployment under the singleton subsystem - with this node as the
   provider: the singleton runs here.

## Run it

```bash
mvn clean verify -pl :ha-singleton-deployment,:ha-singleton-deployment-harness -am
```

or, from this directory:

```bash
mvn clean verify
```

The harness module provisions a WildFly server, packages it into
`ha-singleton-deployment-harness/target/ha-singleton-deployment-harness-bootable.jar`, starts it on the management
port 9990 and the HTTP port 8080, and runs the integration test against it. Ports 8080 and 9990 must be free.