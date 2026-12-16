---
name: verify-build-and-sync
description: >
  Use before finishing any code change that touches `proto/`, `linux-client/`,
  or `android-agent/` to verify cross-platform compilation, Protobuf parity,
  and unit tests.
---

# Verify Build & Cross-Platform Sync

Before reporting a task as complete, run the workspace verification script to ensure neither the Rust Linux client nor the Kotlin Android agent is broken.

## Execution

Run the bundled verification script from the repository root:

```bash
bash .agents/skills/verify-build-and-sync/scripts/check_all.sh