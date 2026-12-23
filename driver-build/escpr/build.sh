#!/bin/sh
# Builds libdrvescprJNI.so for arm64-v8a and x86_64 with the Android NDK and
# packages the app driver pack into app/src/main/assets/driver/packs/.
#
# The pack carries no PPDs: the ESC/P-R engine is model-agnostic (job
# attributes come in via the positional argv; stdin carries a page-count
# byte followed by raw rows).
#
# Prereqs: Android NDK 27 at $NDK.
set -e
ROOT=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$ROOT/../.." && pwd)
BUILD=${1:-$ROOT/build}
NDK=${NDK:-/Users/mnhkahn/Library/Android/sdk/ndk/27.0.12077973}
BIN=$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin
SRC=$BUILD/epson-inkjet-printer-escpr-1.8.10
ASSETS=$REPO/app/src/main/assets/driver/packs

rm -rf "$BUILD"
mkdir -p "$BUILD/out/x86_64" "$BUILD/out/arm64-v8a" "$BUILD/out/lib" \
         "$BUILD/pack/stage_x86" "$BUILD/pack/stage_arm" "$BUILD/pack/data/ppd"

"$ROOT/fetch.sh" "$BUILD"

cd "$SRC"
patch -p1 < "$ROOT/patches/escpr-1.8.10-cprint.patch"
cp "$ROOT/cfg/config.h" "$BUILD/config.h"

# Feature defines from upstream src/lib/Makefile.am — without the protocol
# switches the job function tables stay empty and SendCommand jumps to NULL.
DEFS="-DGCOMSW_PRT_USE_USB -DGCOMSW_PRT_USE_LPR -DGCOMSW_PRT_USE_RAW -DGCOMSW_EL_CDLABEL -DGCOMSW_EF_MAINTE -DEPS_FILTER -DGCOMSW_ASYNCJOB_SUPPORT -DGCOMSW_RAWFILE_SUPPORT"
WARN="-Wno-implicit-function-declaration -Wno-int-conversion" # 2013-era code, implicit decls
COMMON="-fPIC -fcommon -DHAVE_CONFIG_H -Dmain=escpr_main $DEFS $WARN -I $BUILD -I src -I lib -O2 -w"
SRCS="src/filter.c src/mem.c src/str.c src/err.c src/debug.c src/custompage.c \
src/linux_cmn.c src/xfifo.c \
lib/epson-cbt.c lib/epson-escpr-api.c lib/epson-escpr-dbg.c \
lib/epson-escpr-mem.c lib/epson-escpr-pm.c lib/epson-escpr-services.c \
lib/epson-layout.c lib/epson-net-lpr.c lib/epson-net-raw.c \
lib/epson-net-snmp.c lib/epson-protocol.c lib/epson-usb.c"

for pair in "x86_64:x86_64-linux-android28" "arm64-v8a:aarch64-linux-android28"; do
  abi=${pair%%:*}
  tri=${pair##*:}
  for src in $SRCS; do
    base=$(basename "$src" .c)
    "$BIN/$tri-clang" $COMMON -c "$src" -o "$BUILD/out/$abi/$base.o"
  done
  "$BIN/$tri-clang" -fPIC -c "$ROOT/jni/drv_escpr_jni.c" -o "$BUILD/out/$abi/drv_escpr_jni.o"
  "$BIN/$tri-clang" -shared -o "$BUILD/out/lib/libdrvescprJNI_$abi.so" "$BUILD/out/$abi/"*.o -llog -lm
  stage=$([ "$abi" = x86_64 ] && echo stage_x86 || echo stage_arm)
  cp "$BUILD/out/lib/libdrvescprJNI_$abi.so" "$BUILD/pack/$stage/libdrvescprJNI.so"
  echo "linked $abi"
done

cd "$BUILD/pack"
export COPYFILE_DISABLE=1
tar --no-xattrs -cJf exec_x86_64.txz -C stage_x86 libdrvescprJNI.so
tar --no-xattrs -cJf exec_arm_64.txz -C stage_arm libdrvescprJNI.so
tar --no-xattrs -cJf data.txz -C data ppd
COPYFILE_DISABLE=1 zip -q pkg_drv_escpr_1_8_10.zip exec_x86_64.txz exec_arm_64.txz data.txz

mkdir -p "$ASSETS"
cp pkg_drv_escpr_1_8_10.zip "$ASSETS/"
echo "pack written to $ASSETS/pkg_drv_escpr_1_8_10.zip"
