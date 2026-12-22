#!/bin/bash
# Runs build.sh inside the pinned Debian image (see buildFfmpeg in build.gradle.kts): installs the
# compilers from Debian, then builds. Mounted: /tools (this folder, read-only), /src (the verified
# tarballs, read-only), /out.
set -euo pipefail
target=$1; tarball=$2; x264tar=$3
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
pkgs="build-essential nasm xz-utils"
[ "$target" = windows-x64 ] && pkgs="$pkgs gcc-mingw-w64-x86-64-win32 binutils-mingw-w64-x86-64"
apt-get install -y -qq --no-install-recommends $pkgs > /dev/null
sed 's/\r$//' /tools/build.sh > /tmp/build.sh
bash /tmp/build.sh "$target" "/src/$tarball" /out "/src/$x264tar" /tools
