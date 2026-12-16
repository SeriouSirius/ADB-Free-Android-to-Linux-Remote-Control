```bash
#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
cd "$ROOT_DIR"

echo "=== [1/3] Checking Protobuf Schema ==="
if [[ -f "proto/remote_v1.proto" ]]; then
  if command -v protoc >/dev/null 2>&1; then
    protoc --proto_path=proto --descriptor_set_out=/dev/null proto/remote_v1.proto
    echo "OK: proto/remote_v1.proto is valid."
  else
    echo "WARN: protoc not found in PATH; skipping standalone proto check."
  fi
else
  echo "WARN: proto/remote_v1.proto not found yet."
fi

echo ""
echo "=== [2/3] Checking Rust Linux Client (linux-client/) ==="
if [[ -f "linux-client/Cargo.toml" ]]; then
  (
    cd linux-client
    cargo check --all-targets
    cargo test
  )
  echo "OK: linux-client passed check and tests."
else
  echo "WARN: linux-client/Cargo.toml not found yet."
fi

echo ""
echo "=== [3/3] Checking Kotlin Android Agent (android-agent/) ==="
if [[ -f "android-agent/gradlew" ]]; then
  (
    cd android-agent
    ./gradlew testDebugUnitTest assembleDebug --no-daemon
  )
  echo "OK: android-agent passed unit tests and debug build."
else
  echo "WARN: android-agent/gradlew not found yet."
fi

echo ""
echo "=== All available checks completed successfully ==="