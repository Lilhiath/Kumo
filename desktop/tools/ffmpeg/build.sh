#!/bin/bash
# Kumo desktop: the FFmpeg that plays videos, built from the official source tarball (hash pinned
# in build.gradle.kts after checking its GPG signature) with ONLY what Kumo needs: the MP4/MOV
# demuxer, the H.264, H.265, MPEG-4, AAC, Opus, MP3 and AMR decoders, raw frames and PCM out
# through pipes. No network, no files, no devices, no external libraries (--disable-autodetect):
# a far smaller attack surface than a full build. It always runs in a sandbox (see Sandbox.kt).
# LGPL 2.1 or later (no --enable-gpl / --enable-nonfree).
#
# Then, for video calls, two small programs of Kumo's own (sources next to this script):
#   kumo-vdec  decodes the other side's H.264 with the same FFmpeg libraries; runs in the sandbox
#              like ffmpeg (it handles data from the network).
#   kumo-vcam  the computer's camera, encoded with x264 (built here from Debian's source tarball,
#              hash pinned in build.gradle.kts after checking the signature of Debian's .dsc).
#              GPL (x264 is GPLv2 or later; Kumo is GPLv3).
#
#   build.sh <target> <ffmpeg-x.y.tar.xz> <out dir> <x264 orig tarball> <tools dir>
#            target: windows-x64 | linux-x64 | linux-arm64
#
# windows-x64 is cross-compiled with mingw-w64 (run in the Debian image named in build.gradle.kts);
# Linux builds natively (static, so it needs nothing inside the sandbox).
set -euo pipefail
target=$1; tarball=$2; out=$3; x264tar=$4; tools=$5
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
tar -xJf "$tarball" -C "$work"
cd "$work"/ffmpeg-*
ff=$(pwd)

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

# ---------------------------------------------------------------- x264 (static library only)
mkdir -p "$work/x264src"
tar -xJf "$x264tar" -C "$work/x264src"
cd "$work"/x264src/x264-*
xflags=(--enable-static --disable-cli --disable-opencl --disable-avs --disable-swscale --disable-lavf
  --disable-ffms --disable-gpac --disable-lsmash --bit-depth=8 --chroma-format=420 --prefix="$work/x264")
case "$target" in
  windows-x64) xflags+=(--host=x86_64-w64-mingw32 --cross-prefix=x86_64-w64-mingw32-) ;;
  *) xflags+=(--enable-pic --extra-cflags="-fPIE -fstack-protector-strong -fno-strict-overflow -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2") ;;
esac
./configure "${xflags[@]}" > "$work/x264-configure.log" 2>&1 || { tail -40 "$work/x264-configure.log"; tail -40 config.log; exit 1; }
make -j"$(nproc)" > "$work/x264-make.log" 2>&1 || { tail -60 "$work/x264-make.log"; exit 1; }
make install-lib-static > /dev/null
x264dir=$(pwd)
cd "$ff"

# ---------------------------------------------------------------- Kumo's call programs
cflags=(-O2 -std=gnu11 -Wall -I"$ff")
avlibs=("$ff/libavcodec/libavcodec.a" "$ff/libswresample/libswresample.a" "$ff/libswscale/libswscale.a" "$ff/libavutil/libavutil.a")
if [ "$target" = windows-x64 ]; then
  cc=x86_64-w64-mingw32-gcc
  ld=(-static -Wl,--dynamicbase -Wl,--nxcompat -Wl,--high-entropy-va)
  vdec=kumo-vdec.exe; vcam=kumo-vcam.exe
  $cc "${cflags[@]}" "$tools/kumo-vdec.c" -o $vdec "${avlibs[@]}" -lbcrypt "${ld[@]}"
  $cc "${cflags[@]}" -I"$work/x264/include" "$tools/kumo-vcam.c" -o $vcam "$work/x264/lib/libx264.a" \
    "$ff/libswscale/libswscale.a" "$ff/libavutil/libavutil.a" \
    -lmfplat -lmfreadwrite -lmf -lmfuuid -lole32 -luuid -lbcrypt "${ld[@]}"
else
  cc=gcc
  hard=(-fPIE -fstack-protector-strong -fno-strict-overflow -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=2)
  ld=(-static-pie -Wl,-z,relro -Wl,-z,now)
  vdec=kumo-vdec; vcam=kumo-vcam
  $cc "${cflags[@]}" "${hard[@]}" "$tools/kumo-vdec.c" -o $vdec "${avlibs[@]}" -lm -lpthread "${ld[@]}"
  $cc "${cflags[@]}" "${hard[@]}" -I"$work/x264/include" "$tools/kumo-vcam.c" -o $vcam "$work/x264/lib/libx264.a" \
    "$ff/libswscale/libswscale.a" "$ff/libavutil/libavutil.a" -lm -lpthread "${ld[@]}"
fi
$strip $vdec $vcam

# Windows: the programs run in the sandbox import only kernel32, msvcrt and bcrypt (no
# user32/shell32/gdi32: Win32k stays off). kumo-vcam needs Media Foundation and runs outside it.
if [ "$target" = windows-x64 ]; then
  for p in "$exe" $vdec; do
    if x86_64-w64-mingw32-objdump -p "$p" | grep -iE 'DLL Name: (user32|shell32|gdi32)'; then
      echo "$p imports GUI libraries" >&2; exit 1
    fi
  done
fi
# Linux: they must need no shared library (the sandbox has none).
if [ "${target%%-*}" = linux ]; then
  for p in "$exe" $vdec $vcam; do
    if ldd "$p" 2>&1 | grep -q '=>'; then echo "$p is not static" >&2; exit 1; fi
  done
fi
mkdir -p "$out"
cp "$exe" $vdec $vcam "$out/"
# License texts shipped next to the programs (legal/licenses in the packages).
cp LICENSE.md "$out/ffmpeg-LICENSE.md"
cp COPYING.LGPLv2.1 "$out/ffmpeg-COPYING.LGPLv2.1.txt"
cp RELEASE "$out/ffmpeg-version.txt"
cp "$x264dir/COPYING" "$out/x264-COPYING.txt"
basename "$x264tar" > "$out/x264-version.txt"
for p in "$exe" $vdec $vcam; do echo "built $out/$p ($(stat -c %s "$p") bytes)"; done
