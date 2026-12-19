# Repository instructions for AI coding agents

This repository provides JUnit 5 test extensions that run WildFly bootable JARs in the same JVM as the test, plus
13 ready-made embedded test-resource libraries (broker, databases, HTTP stubs, LDAP, ...).

## Adopting this project in a repository: the `bootable-test` skill

The complete integration recipe ships as a self-contained agent skill at
[`.agents/skills/bootable-test/`](../.agents/skills/bootable-test/SKILL.md):

- `SKILL.md` — the workflow: gather the application's facts, provision the bootable JAR with the minimal Galleon
  layers (two-module pattern), write the `*IT`, wire test resources, run and verify; plus the known pitfalls. Its
  analysis mode answers migration-candidate questions (which tests are already bootable-JAR based, which are
  embedded-container tests such as openejb-junit, which test-resource libraries they need).
- `references/layer-selection.md` — the feature → layer decision table, the proven layer sets of the five migrated
  quickstarts, and the full layer list (verified against `wildfly-galleon-pack:42.0.0.Final`).
- `references/libraries.md` — every test-resource library: configuration properties, bean API, wiring modes.
- `references/annotation-reference.md` — every `@BootableExtension` attribute, the `WildFlyCli` API,
  `BootableRunner` outside JUnit, server reuse, troubleshooting.
- `references/worked-example.md` — one complete example end to end.
- `assets/` — copy-paste templates: the two module POMs, the harness `web.xml`, the `*IT` skeleton, the example
  README.

When a task in this repository asks to test a WildFly / Jakarta EE application on a bootable JAR, to migrate a
WildFly quickstart into a `test-bootable-examples` module, or to list the migration candidates of a project's
tests, read `.agents/skills/bootable-test/SKILL.md` and follow it.
The published documentation is at <https://ralfbattenfeld.github.io/bootable-test-extensions/>.

## Repository conventions

- The recipe for adding a new example module under `test-bootable-examples/` is `AGENTS.md` in the root.
- The skill under `.agents/skills/bootable-test/` mirrors `AGENTS.md` and the documentation pages; when the recipe
  changes (new layers, new libraries, changed conventions), update the skill in the same change.