#!/usr/bin/env bash
set -euo pipefail

ndk_dir=$1
work_dir=$2
output_binary=$3

toolchain="$ndk_dir/toolchains/llvm/prebuilt/linux-x86_64"
api_level=29
cc="$toolchain/bin/aarch64-linux-android${api_level}-clang"
cxx="$toolchain/bin/aarch64-linux-android${api_level}-clang++"
archive_dir="$work_dir/downloads"
source_dir="$work_dir/source"
build_dir="$work_dir/build"
install_dir="$work_dir/install"
archive="$archive_dir/ffmpeg-9.1.tar.xz"

mkdir -p "$archive_dir" "$(dirname "$output_binary")"
if [[ ! -f "$archive" ]]; then
    curl --fail --location --retry 3 \
        https://ffmpeg.org/releases/ffmpeg-9.1.tar.xz \
        --output "$archive"
fi

if [[ ! -f "$source_dir/configure" ]]; then
    mkdir -p "$source_dir"
    tar -xJf "$archive" --strip-components=1 -C "$source_dir"
fi

mkdir -p "$build_dir" "$install_dir"
cd "$build_dir"
"$source_dir/configure" \
    --prefix="$install_dir" \
    --target-os=android \
    --arch=aarch64 \
    --enable-cross-compile \
    --cross-prefix="$toolchain/bin/aarch64-linux-android-" \
    --cc="$cc" \
    --cxx="$cxx" \
    --ar="$toolchain/bin/llvm-ar" \
    --ranlib="$toolchain/bin/llvm-ranlib" \
    --strip="$toolchain/bin/llvm-strip" \
    --sysroot="$toolchain/sysroot" \
    --enable-neon \
    --enable-pic \
    --enable-static \
    --disable-shared \
    --disable-debug \
    --disable-doc \
    --disable-ffplay \
    --disable-ffprobe \
    --disable-network \
    --disable-autodetect \
    --enable-avfilter \
    --enable-filter=ebur128,loudnorm,alimiter,stereotools,equalizer,aresample,amix \
    --extra-cflags="-O3 -fPIC" \
    --extra-ldflags="-Wl,-z,max-page-size=16384"

make -j"${FFMPEG_BUILD_JOBS:-2}"
make install
install -m 0755 "$install_dir/bin/ffmpeg" "$output_binary"
