#!/bin/bash
# Kumo desktop: Linux x64 build in eclipse-temurin:21-jdk. Sources read-only in /src, results in /out.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
# build-essential + nasm: FFmpeg and x264 are compiled from source (tools/ffmpeg/build.sh);
# bubblewrap: the decoders' sandbox, for the tests (needs the container started with
# --security-opt seccomp=unconfined, see README); libgl1: Skia loads it, as on any Linux desktop.
apt-get install -y -qq --no-install-recommends binutils fakeroot dpkg-dev libsecret-tools xz-utils build-essential nasm bubblewrap libgl1 > /dev/null
cp -r /src /work
cd /work/desktop
sed -i 's/\r$//' gradlew && chmod +x gradlew
status=0
./gradlew --no-daemon --console=plain test testTrimmedRuntime packageDeb packagePortableTar || status=$?
mkdir -p /out/test-results
cp -r build/test-results/. /out/test-results/ 2>/dev/null || true
cp build/compose/binaries/main/deb/*.deb /out/ 2>/dev/null || true
cp build/portable/*.tar.gz /out/ 2>/dev/null || true
cp -r build/app-resources/common/legal /out/legal 2>/dev/null || true
echo "GRADLE EXIT $status"
exit $status
