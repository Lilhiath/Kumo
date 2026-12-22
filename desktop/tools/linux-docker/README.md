# Linux build and checks in Docker (from Windows)

The sources are copied into a staging folder and mounted read-only, so the Windows `build/` is
never touched; results land in an output folder. Image pinned by digest.

```powershell
# from the Kumo repository root
$s="$env:TEMP\kumo-linux-src"; $o="$env:TEMP\kumo-linux-out"
Remove-Item -Recurse -Force $s,$o -ErrorAction SilentlyContinue; New-Item -ItemType Directory $o | Out-Null
robocopy desktop "$s\desktop" /E /XD build .gradle .kotlin dist .git .idea
robocopy app\src\main\java "$s\app\src\main\java" /E
# the wallpapers are the phone's files (see build.gradle.kts)
robocopy app\src\main\res\drawable-nodpi "$s\app\src\main\res\drawable-nodpi" wall_*.webp
$img = "eclipse-temurin@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d"
$t = "$PWD\desktop\tools\linux-docker"
docker run --rm --security-opt seccomp=unconfined -v "${s}:/src:ro" -v "${t}:/script:ro" -v "${o}:/out" -v kumo-gradle-cache:/root/.gradle $img bash /script/build.sh
```

`seccomp=unconfined`: Docker's default filter forbids the user namespaces bubblewrap needs, so the
sandboxed decoder tests (VideoTest, CallVideoTest) would fail inside the container. Kumo itself is
unaffected: where bubblewrap can't start, it refuses to decode instead of decoding unsandboxed.

- `build.sh`: test + testTrimmedRuntime + .deb + portable .tar.gz (test results and packages in /out).
- `tor.sh`: real Tor on the trimmed runtime (AccountTorTest, obfs4 bridges), minutes.
- `keyring.sh`: SecretVaultTest against a real gnome-keyring in a dbus session.
- `install.sh`: in a clean `ubuntu:24.04`, mount the folder with the .deb at /pkg:
  install, start on Xvfb for 40 s, data folder permissions, uninstall.
