# Skeleton template for a new example module

The starting point for migrating a new WildFly quickstart into `test-bootable-examples/`. The files here are **not
built by the reactor** — they carry placeholders and are meant to be copied into a new module directory and filled
in. The full recipe, including the judgment parts (layer selection, the assertions that prove the feature), is in the
root `AGENTS.md`; read that first, then use this template.

## The steps

1. Copy this directory to `test-bootable-examples/test-bootable-example-<name>/` and rename the files:

   | Template file | New file |
   | --- | --- |
   | `example-module-pom.xml` | `pom.xml` (the module aggregator) |
   | `app-pom.xml` | `<name>/pom.xml` (the application module) |
   | `harness-pom.xml` | `<name>-harness/pom.xml` |
   | `harness-web.xml` | `<name>-harness/src/main/webapp/WEB-INF/web.xml` |
   | `ExampleIT.java` | `<name>-harness/src/test/java/io/github/ralfbattenfeld/test/bootable/extension/example/<package>/@Name@IT.java` |
   | `example-readme.md` | `README.md` (the module README) |

2. Copy the quickstart's application sources **unchanged** into the `<name>/` module (its `src/`, its
   `webapp`/`resources`, any descriptor). Do not copy the quickstart's own tests — the `@Name@IT` replaces them.
3. Fill in the tokens (the table below) in all the copied files.
4. Choose the Galleon layers in `harness-pom.xml` — the cheat sheet is
   `test-bootable-extension-docs/src/main/asciidoc/galleon-layers.adoc`, and the `management` layer is always
   required. Replace the placeholder layer comment with one comment per `<enabled>` layer saying which part of the
   quickstart needs it.
5. Fill in the integration test: the Javadoc (what the quickstart does, how the manual steps map onto the test), the
   `@BeforeAll` deployment (plus any CLI configuration the quickstart's script carries, before the deploy) and the
   assertions that prove the feature — HTTP check, server-log check and management-model check, the three patterns of
   `AGENTS.md`.
6. Register the module: add `<module>test-bootable-example-<name></module>` to `test-bootable-examples/pom.xml`
   (with a comment, like the existing entries) and add the example to the `test-bootable-examples` row of the module
   table in the root `README.md`.
7. Verify: `mvn clean verify -pl test-bootable-examples/test-bootable-example-<name> -am` must end in BUILD SUCCESS
   with the failsafe report showing `errors="0" failures="0"`.

## The tokens

| Token | Meaning | Example (the ha-singleton-deployment quickstart) |
| --- | --- | --- |
| `@name@` | the quickstart name, kebab-case: the module directory suffix, the artifact suffix, the context root, the WAR name | `ha-singleton-deployment` |
| `@Name@` | the quickstart name in PascalCase: the test class name | `HaSingletonDeployment` |
| `@package@` | the `@name@` without separators: the last segment of the test's package | `hasingletondeployment` |
| `@summary@` | one sentence: what the quickstart does and what the example proves | a `@Startup @Singleton` enterprise bean whose timer runs as a cluster-wide singleton service |
| `@quickstart-url@` | the URL of the quickstart in the upstream repository | `https://github.com/wildfly/quickstart/tree/main/ha-singleton-deployment` |
| `@layers@` | the layers the harness enables, in prose | the EJB container, the local singleton subsystem, the servlet container, the deployment scanner and the management interface |
| `@checks@` | the checks of the quickstart's own README, in prose | the static page answers, the timer logs its run in the server log, the primary provider of the singleton deployment is this node |

## What the template deliberately does not contain

- the quickstart application sources — they are the quickstart's own, copied unchanged;
- the quickstart's own `*IT` tests — the example's `@Name@IT` replaces them;
- a test resource library dependency (`test-bootable-library-artemis`, `-opentelemetry`, …) — add one to
  `harness-pom.xml` only when the test needs a broker / collector / stub in its own JVM (see the `helloworld-mdb`
  and `opentelemetry-tracing` examples for that pattern).