#!/bin/bash
# Kumo desktop: the FFmpeg that plays videos, built from the official source tarball (hash pinned
# in build.gradle.kts after checking its GPG signature) with ONLY what Kumo needs: the MP4/MOV
# demuxer, the H.264, H.265, MPEG-4, AAC, Opus, MP3 and AMR decoders, raw frames and PCM out
# through pipes. No network, no files, no devices, no external libraries (--disable-autodetect):
# a far smaller attack surface than a full build. It always runs in a sandbox (see Sandbox.kt).
# LGPL 2.1 or later (no --enable-gpl / --enable-nonfree).
#
#   build.sh <target> <ffmpeg-x.y.tar.xz> <out dir>       target: windows-x64 | linux-x64 | linux-arm64
#
# windows-x64 is cross-compiled with mingw-w64 (run in the Debian image named in build.gradle.kts);
# Linux builds natively (static, so it needs nothing inside the sandbox).
set -euo pipefail
target=$1; tarball=$2; out=$3
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
tar -xJf "$tarball" -C "$work"
cd "$work"/ffmpeg-*

flags=(
  --disable-everything --disable-autodetect --disable-network --disable-doc --disable-debug
  --disable-programs --enable-ffmpeg --disable-avdevice --disable-iconv
  --enable-static --disable-shared
  --enable-avcodec --enable-avformat --enable-avfilter --enable-swscale --enable-swresample
  --enable-protocol=pipe
  --enable-demuxer=mov
  --enable-decoder=h264,hevc,mpeg4,aac,opus,mp3,amrnb,amrwb
  --enable-parser=h264,hevc,mpeg4video,aac,opus,mpegaudio
  --enable-filter=scale,format,fps,aresample,aformat,transpose,hflip,vflip,null,anull
  --enable-encoder=rawvideo,pcm_s16le
  --enable-muxer=rawvideo,pcm_s16le
  --enable-x86asm
)
case "$target" in
  windows-x64)
    flags+=(--target-os=mingw32 --arch=x86_64 --cross-prefix=x86_64-w64-mingw32- --enable-w32threads
      --extra-ldflags="-static -Wl,--dynamicbase -Wl,--nxcompat -Wl,--high-entropy-va")
    exe=ffmpeg.exe; strip=x86_64-w64-mingw32-strip ;;
  linux-x64|linux-arm64)
    [ "$target" = linux-arm64 ] && flags=("${flags[@]/--enable-x86asm/}")
    # The hardening of --toolchain=hardened, but static (its "-pie" would make it dynamic).
    flags+=(--enable-pthreads --enable-pic
      --extra-cflags="-fPIE -fstack-protector-strong -fno-strict-overflow -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2"
      --extra-ldflags="-Wl,-z,relro -Wl,-z,now" --extra-ldexeflags=-static-pie)
    exe=ffmpeg; strip=strip ;;
  *) echo "unknown target $target" >&2; exit 2 ;;
esac

./configure "${flags[@]}" > "$work/configure.log" || { tail -40 "$work/configure.log"; tail -60 ffbuild/config.log; exit 1; }
if [ "$target" = windows-x64 ]; then
  # Build configuration only (the sources stay unmodified): no CommandLineToArgvW, so no shell32
  # and with it no user32. The decoder then never touches the graphical subsystem, which lets
  # Kumo start it with Win32k system calls disabled (see Sandbox.kt). Kumo's arguments are ASCII.
  sed -i 's/^#define HAVE_COMMANDLINETOARGVW 1$/#define HAVE_COMMANDLINETOARGVW 0/' config.h
  sed -i 's/-lshell32//g' ffbuild/config.mak
  grep -q '^#define HAVE_COMMANDLINETOARGVW 0$' config.h || { echo "CommandLineToArgvW still enabled" >&2; exit 1; }
fi
make -j"$(nproc)" > "$work/make.log" 2>&1 || { tail -60 "$work/make.log"; exit 1; }
$strip "$exe"
# Windows: only kernel32, msvcrt and bcrypt (no user32/shell32/gdi32: Win32k stays off).
if [ "$target" = windows-x64 ] && x86_64-w64-mingw32-objdump -p "$exe" | grep -iE 'DLL Name: (user32|shell32|gdi32)'; then
  echo "ffmpeg.exe imports GUI libraries" >&2; exit 1
fi
# Linux: must need no shared library (the sandbox has none).
if [ "${target%%-*}" = linux ] && ldd "$exe" 2>&1 | grep -q '=>'; then echo "ffmpeg is not static" >&2; exit 1; fi
mkdir -p "$out"
cp "$exe" "$out/"
# License texts shipped next to the program (legal/licenses in the packages).
cp LICENSE.md "$out/ffmpeg-LICENSE.md"
cp COPYING.LGPLv2.1 "$out/ffmpeg-COPYING.LGPLv2.1.txt"
cp RELEASE "$out/ffmpeg-version.txt"
echo "built $out/$exe ($(stat -c %s "$out/$exe") bytes)"
