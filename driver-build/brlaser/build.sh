#!/bin/sh
# Builds libdrvbrlaserJNI.so for arm64-v8a and x86_64 with the Android NDK,
# then packages the app driver pack into app/src/main/assets/driver/packs/.
#
# Layout produced in a scratch dir (default ./build):
#   build/brlaser-6.2.8/          pristine upstream source, patched in place
#   build/out/<abi>/*.o           per-ABI objects
#   build/out/lib/*.so            linked drivers
#   build/pack/                   staged pack contents
#   pkg_drv_brlaser_6_2.zip       final pack, copied into app assets
#
# Prereqs: Android NDK 27 at $NDK (or the default sdk path below).
set -e
ROOT=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$ROOT/../.." && pwd)
BUILD=${1:-$ROOT/build}
NDK=${NDK:-/Users/mnhkahn/Library/Android/sdk/ndk/27.0.12077973}
BIN=$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin
SRC=$BUILD/brlaser-6.2.8
ASSETS=$REPO/app/src/main/assets/driver/packs

rm -rf "$BUILD"
mkdir -p "$BUILD/out/x86_64" "$BUILD/out/arm64-v8a" "$BUILD/out/lib" "$BUILD/pack/data"

"$ROOT/fetch.sh" "$BUILD"

cd "$SRC"
patch -p1 < "$ROOT/patches/brlaser-6.2.8-cprint.patch"
cp "$ROOT/config.h" "$BUILD/config.h"

COMMON="-fPIC -I src -I $ROOT/compat -I $BUILD -O2 -w"
# brlaser 6.2.8 sources
SRCS="src/main.cc src/job.cc src/line.cc src/debug.cc src/brdecode.cc"

for pair in "x86_64:x86_64-linux-android28" "arm64-v8a:aarch64-linux-android28"; do
  abi=${pair%%:*}
  tri=${pair##*:}
  for src in $SRCS; do
    base=$(basename "$src" .cc)
    "$BIN/$tri-clang++" $COMMON -c "$src" -o "$BUILD/out/$abi/$base.o"
  done
  cp "$ROOT/compat/cups_raster_compat.c" "$BUILD/compat_src.c"
  "$BIN/$tri-clang" $COMMON -c "$BUILD/compat_src.c" -o "$BUILD/out/$abi/compat.o"
  "$BIN/$tri-clang" $COMMON -c "$ROOT/jni/drv_brlaser_jni.c" -o "$BUILD/out/$abi/jni.o"
  "$BIN/$tri-clang++" -shared -o "$BUILD/out/lib/libdrvbrlaserJNI_$abi.so" "$BUILD/out/$abi/"*.o \
    -static-libstdc++ -lc++_static -lc++abi -llog
  echo "linked $abi"
done

cp "$BUILD/out/lib/libdrvbrlaserJNI_x86_64.so" "$BUILD/pack/libdrvbrlaserJNI.so"
mkdir -p "$BUILD/pack/stage_x86"
cp "$BUILD/pack/libdrvbrlaserJNI.so" "$BUILD/pack/stage_x86/"
cp "$BUILD/out/lib/libdrvbrlaserJNI_arm64-v8a.so" "$BUILD/pack/stage_arm.so"
mkdir -p "$BUILD/pack/stage_arm"
mv "$BUILD/pack/stage_arm.so" "$BUILD/pack/stage_arm/libdrvbrlaserJNI.so"

# Generic Brother mono PPD (hand-written; QL-1150-compatible subset)
mkdir -p "$BUILD/pack/data/ppd"
cp "$ROOT/ppd/generic-brother-mono.ppd" "$BUILD/pack/data/ppd/"

cd "$BUILD/pack"
export COPYFILE_DISABLE=1
tar --no-xattrs -cJf exec_x86_64.txz -C stage_x86 libdrvbrlaserJNI.so
tar --no-xattrs -cJf exec_arm_64.txz -C stage_arm libdrvbrlaserJNI.so
tar --no-xattrs -cJf data.txz -C data ppd
COPYFILE_DISABLE=1 zip -q pkg_drv_brlaser_6_2.zip exec_x86_64.txz exec_arm_64.txz data.txz

mkdir -p "$ASSETS"
cp pkg_drv_brlaser_6_2.zip "$ASSETS/"
echo "pack written to $ASSETS/pkg_drv_brlaser_6_2.zip"
