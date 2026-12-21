---
description: Analyses the project's tests read-only and lists the migration candidates for bootable-test (bootable-JAR based? embedded-container test? libraries required?).
allowPromptArgument: true
---

Read `${CLAUDE_PLUGIN_ROOT}/skills/bootable-test/SKILL.md` and apply its **Analysis mode — the migration candidate
list** section to the scope described below. This is a read-only analysis: do not change any file.

Scope: $prompt

Scan the build and test sources as the skill describes, and deliver a table with one row per test (or per
module, when the tests are grouped into scenarios) and exactly these columns:

- a) **Bootable-JAR based?** — already migrated (`@BootableExtension(s)`, or `wildfly-maven-plugin` with
  `bootable-jar=true`); these rows need nothing.
- b) **Embedded-container test assembling the deployment?** — openejb-junit (`OpenEJBRunner`), Arquillian
  embedded, Weld SE, TomEE embedded, or plain in-JUnit container bootstrapping; name the framework.
- c) **Library extensions required?** — map the external services to the test-resource libraries of
  `references/libraries.md` next to the SKILL.md (library name + wiring mode A/B), or "none".

Add a one-line migration note per candidate: which layers it would need and which manual steps its `*IT` would
have to replay. When the analysis is done, wait for the user — only migrate a candidate on an explicit request,
then follow the `/migrate-test` command's workflow.