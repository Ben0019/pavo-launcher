#!/usr/bin/env bash
# Rebuilds libs/arm64-v8a/libpavo_ffmpeg.so with FFmpeg 7.1.1 + x264.
# Requires Android NDK r27c and a host C compiler / make.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILD="${BUILD_DIR:-/tmp/pavo-ffmpeg-build}"
NDK="${ANDROID_NDK_ROOT:-$HOME/Work/.local-toolchain/android-ndk-r27c}"
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TC/aarch64-linux-android31-clang"
CXX="$TC/aarch64-linux-android31-clang++"
AR="$TC/llvm-ar"
RANLIB="$TC/llvm-ranlib"
STRIP="$TC/llvm-strip"
mkdir -p "$BUILD"
cd "$BUILD"
[ -f ffmpeg-7.1.1.tar.xz ] || curl -fL -o ffmpeg-7.1.1.tar.xz https://ffmpeg.org/releases/ffmpeg-7.1.1.tar.xz
[ -f x264-master.tar.gz ] || curl -fL -o x264-master.tar.gz https://github.com/mirror/x264/archive/refs/heads/master.tar.gz
[ -d x264 ] || { tar xf x264-master.tar.gz && mv x264-master x264; }
[ -d ffmpeg-7.1.1 ] || tar xf ffmpeg-7.1.1.tar.xz

cd "$BUILD/x264"
export CC AS="$CC" AR RANLIB STRIP
./configure --host=aarch64-linux-android --enable-static --enable-pic \
  --disable-cli --disable-opencl --disable-avs --disable-swscale --disable-lavf \
  --disable-ffms --disable-gpac --prefix="$BUILD/prefix" --extra-cflags="-O3 -fPIC"
make -j"$(nproc)"
make install

cd "$BUILD/ffmpeg-7.1.1"
export PKG_CONFIG_PATH="$BUILD/prefix/lib/pkgconfig"
export PKG_CONFIG_LIBDIR="$BUILD/prefix/lib/pkgconfig"
./configure --prefix="$BUILD/final" --target-os=android --arch=aarch64 --cpu=armv8-a \
  --enable-cross-compile --cc="$CC" --cxx="$CXX" --ar="$AR" --ranlib="$RANLIB" \
  --strip="$STRIP" --disable-everything --disable-doc --disable-debug \
  --disable-autodetect --disable-network --enable-small --enable-gpl \
  --enable-libx264 --enable-ffmpeg --enable-protocol=file,pipe --enable-demuxer=mov \
  --enable-decoder=h264 --enable-decoder=hevc --enable-parser=h264 \
  --enable-parser=hevc --enable-encoder=libx264 --enable-muxer=mp4 \
  --extra-cflags="-O3 -fPIC -I$BUILD/prefix/include" \
  --extra-ldflags="-L$BUILD/prefix/lib" --extra-libs="-lm" --pkg-config-flags="--static"
make -j"$(nproc)"
"$STRIP" ffmpeg
mkdir -p "$ROOT/libs/arm64-v8a"
cp ffmpeg "$ROOT/libs/arm64-v8a/libpavo_ffmpeg.so"
ls -lh "$ROOT/libs/arm64-v8a/libpavo_ffmpeg.so"
