# modcron-plugin-kit

A small Java library that Modcron plugins shade into their own jar: house rules for HTTP calls, a skeleton for polling triggers, and a test kit. It is not part of the Modcron Node API and has its own version.

**Status: just started.** There is no code yet. The design is being written; this README will say what the library offers once it does.

## Build

Needs Java 26 or newer and Maven. **This repository cannot be built from outside yet:** it compiles against the Modcron Node API (`com.modcron:modcron-node-api`), which is not public yet. The Node API will be published as its own public repository.

## Licence

Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Copyright 2026 Luumo Factory Limited.
