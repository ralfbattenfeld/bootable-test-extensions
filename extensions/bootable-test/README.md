# Bootable Test extension

A **Junie / Claude Code extension** (plugin) that packages the [bootable-test](https://github.com/ralfbattenfeld/bootable-test-extensions)
integration recipe: it lets your AI coding agent migrate a WildFly or Jakarta EE application to integration
testing on a WildFly **bootable JAR** — provisioning the server with the minimal Galleon layers, writing the
`*IT` that deploys and asserts, and wiring embedded test resources (broker, database, HTTP stub, LDAP, ...) —
without Docker and without a managed server.

The parent repository doubles as the extension marketplace, so the extension installs straight from GitHub.

## What it contains

| Component | Path | What it does |
| --- | --- | --- |
| Skill | `skills/bootable-test/SKILL.md` | The 5-step migration workflow (gather app facts → pick layers → scaffold → write the `*IT` → run/verify), the Analysis mode for migration candidate lists, and the pitfalls list. |
| Skill reference | `skills/bootable-test/references/` | `layer-selection.md` (feature→layer table, proven layer sets, the full Galleon layer list), `libraries.md` (the 13 test-resource libraries), `annotation-reference.md` (every `@BootableExtension` attribute), `worked-example.md` (ha-singleton-deployment end to end). |
| Skill assets | `skills/bootable-test/assets/` | Copy-paste templates: module POM, harness POM, harness `web.xml`, `ExampleIT.java`, example README. |
| Command | `commands/migrate-test.md` | `/migrate-test <target>` — runs the full migration workflow. |
| Command | `commands/analyse-test-candidates.md` | `/analyse-test-candidates <scope>` — read-only report: which tests are already bootable-JAR based (a), which are embedded-container tests assembling the deployment (b), which test-resource libraries they would need (c). |

## Install

From a consumer project, in Junie CLI (or Claude Code, which uses the same marketplace format):

```text
/extensions marketplace add ralfbattenfeld/bootable-test-extensions
/extensions install bootable-test
```

Or from a local checkout of this repository:

```text
/extensions marketplace add /path/to/bootable-test-extensions
/extensions install bootable-test
```

Or without any repository access — every release attaches `bootable-test-extension-X.Y.Z.zip`, a small
zip containing only the marketplace manifest and this extension directory. Unpack it and point the agent
at the unpacked folder:

```text
/extensions marketplace add /path/to/unpacked/bootable-test-extension-X.Y.Z
/extensions install bootable-test
```

Choose **project scope** (recorded in `.junie/extensions.json`, committable for the team) or **user scope**
(recorded in `~/.junie/extensions/extensions.json`) when prompted. Installed extensions are available in the
running session — no restart.

## Use

```text
/migrate-test my-order-service
/analyse-test-candidates
```

Or ask in plain language, e.g. *"Analyse the application and list the candidates for bootable-test migration."* —
the skill's description triggers on it.

## Maintaining the extension

The skill inside this extension is a copy of the canonical package at
[`.agents/skills/bootable-test/`](../../.agents/skills/bootable-test) in the parent repository;
`scripts/check-extension-sync.sh` (run by CI) fails when the two drift apart. When the recipe changes — new
layers, new libraries, changed conventions — update the canonical package first, then re-copy it here.
The extension version (`plugin.json`) is versioned independently of the library releases; bump it when the
packaged content changes.