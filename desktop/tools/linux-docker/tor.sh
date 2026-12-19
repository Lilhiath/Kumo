#!/bin/bash
# Real Tor on Linux, on the trimmed (packaged) runtime: account onion reachable + obfs4 bridges.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq --no-install-recommends binutils > /dev/null
cp -r /src /work
cd /work/desktop
sed -i 's/\r$//' gradlew && chmod +x gradlew
export KUMO_TOR_TEST=1 KUMO_BRIDGE_TEST=obfs4 KUMO_PT_DIR=/work/desktop/build/app-resources/linux-x64
status=0
./gradlew --no-daemon --console=plain testTrimmedRuntime --tests AccountTorTest --tests BridgesTest -i 2>&1 \
  | grep -E "bootstrap|self-check|onion|PASSED|FAILED|SKIPPED|BUILD|Tor:|Exception" || true
mkdir -p /out/tor-results && cp -r build/test-results/testTrimmedRuntime/. /out/tor-results/ 2>/dev/null || true
