#!/bin/bash
# Linux key store: SecretVaultTest against a real gnome-keyring (Secret Service) in a dbus session.
set -uo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq --no-install-recommends dbus dbus-x11 gnome-keyring libsecret-tools > /dev/null 2>&1
cp -r /src /work
cd /work/desktop
sed -i 's/\r$//' gradlew && chmod +x gradlew
dbus-run-session -- bash -c '
  printf "test-only" | gnome-keyring-daemon --unlock --components=secrets > /dev/null
  export KUMO_SECRET_SERVICE_TEST=1
  ./gradlew --no-daemon --console=plain -q test --tests SecretVaultTest --tests AppDirsTest
  echo "GRADLE EXIT $?"
'
mkdir -p /out/keyring-results && cp -r build/test-results/test/. /out/keyring-results/ 2>/dev/null || true
