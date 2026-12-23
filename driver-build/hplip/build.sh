#!/bin/sh
# Builds libdrvhplipJNI.so (hpcups CUPS raster filter) for arm64-v8a and
# x86_64 with the Android NDK, packages the app driver pack (with upstream
# hpcups PPDs plus two hand-written generic fallback PPDs), and copies it
# into app/src/main/assets/driver/packs/.
#
# Not built (they need libjpeg/libusb): LJZjStream (LaserJet 1018/1020/1022
# ZJS), LJZxStream/PCLm, LJJetReady, QuickConnect, ModeJpeg, ModeJbig, and
# the HBPL1 chain. EncapsulatorFactory returns NULL for those printer
# languages, which Job::Init turns into a clean NO_PRINTER_SELECTED error.
#
# Prereqs: Android NDK 27 at $NDK.
set -e
ROOT=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$ROOT/../.." && pwd)
BUILD=${1:-$ROOT/build}
NDK=${NDK:-/Users/mnhkahn/Library/Android/sdk/ndk/27.0.12077973}
BIN=$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin
SRC=$BUILD/hplip-3.26.4+dfsg0
ASSETS=$REPO/app/src/main/assets/driver/packs

rm -rf "$BUILD"
mkdir -p "$BUILD/out/x86_64" "$BUILD/out/arm64-v8a" "$BUILD/out/lib" \
         "$BUILD/pack/stage_x86" "$BUILD/pack/stage_arm" "$BUILD/pack/data/ppd"

"$ROOT/fetch.sh" "$BUILD"

cd "$SRC"
patch -p1 < "$ROOT/patches/hplip-3.26.4-cprint.patch"

# Case-sensitivity note: prnt/hpcups/Utils.h vs common/utils.h collide on a
# case-insensitive host FS; the patch rewrites the 4 affected sources to
# include ../../common/utils.h instead.
CPPS="BreakTables ColorMatcher Compressor dbuscomm dj3320ColorMaps dj3600ColorMaps dj400ColorMaps dj4100ColorMaps dj600ColorMaps dj8xxColorMaps dj970ColorMaps Encapsulator EncapsulatorFactory ErnieFilter Halftoner HPCupsFilter Job Lidil LidilCompress LJColor LJFastRaster LJMono Mode10 Mode2 Mode3 Mode9 ModeDeltaPlus Pcl3 Pcl3Gui Pcl3Gui2 Pipeline Processor RasterSender RunLenEncoding Scaler SystemServices Utils"
COMMON="-fPIC -DCONFDIR=\"/data/local/tmp\" -DDISABLE_IMAGEPROCESSOR -I $SRC/prnt/hpcups -I $ROOT/compat -I $SRC/common -I $SRC/io/hpmud -O1 -w"
CPPSTD="-std=gnu++14"

for pair in "x86_64:x86_64-linux-android28" "arm64-v8a:aarch64-linux-android28"; do
  abi=${pair%%:*}
  tri=${pair##*:}
  for c in $CPPS; do
    "$BIN/$tri-clang++" $COMMON $CPPSTD -c "$SRC/prnt/hpcups/$c.cpp" -o "$BUILD/out/$abi/$c.o"
  done
  "$BIN/$tri-clang" $COMMON -c "$SRC/common/utils.c" -o "$BUILD/out/$abi/hpcmn_utils.o"
  "$BIN/$tri-clang" $COMMON -c "$ROOT/compat/cups_raster_compat.c" -o "$BUILD/out/$abi/cups_raster_compat.o"
  "$BIN/$tri-clang" $COMMON -c "$ROOT/compat/ppd_compat.c" -o "$BUILD/out/$abi/ppd_compat.o"
  "$BIN/$tri-clang" -fPIC -c "$ROOT/jni/drv_hplip_jni.c" -o "$BUILD/out/$abi/drv_hplip_jni.o"
  "$BIN/$tri-clang++" -shared -o "$BUILD/out/lib/libdrvhplipJNI_$abi.so" "$BUILD/out/$abi/"*.o \
    -static-libstdc++ -lc++_static -lc++abi -llog -lz
  stage=$([ "$abi" = x86_64 ] && echo stage_x86 || echo stage_arm)
  cp "$BUILD/out/lib/libdrvhplipJNI_$abi.so" "$BUILD/pack/$stage/libdrvhplipJNI.so"
  echo "linked $abi"
done

cp "$SRC/ppd/hpcups/"*.ppd "$BUILD/pack/data/ppd/"
cp "$ROOT/pack_data/Generic-PCL_5e_PCL_XL_Printer.ppd" "$BUILD/pack/data/ppd/"
cp "$ROOT/pack_data/Generic-PCL_5c_PCL_XL_Printer.ppd" "$BUILD/pack/data/ppd/"

cd "$BUILD/pack"
export COPYFILE_DISABLE=1
tar --no-xattrs -cJf exec_x86_64.txz -C stage_x86 libdrvhplipJNI.so
tar --no-xattrs -cJf exec_arm_64.txz -C stage_arm libdrvhplipJNI.so
tar --no-xattrs -cJf data.txz -C data ppd
COPYFILE_DISABLE=1 zip -q pkg_drv_hplip_3_26_4.zip exec_x86_64.txz exec_arm_64.txz data.txz

mkdir -p "$ASSETS"
cp pkg_drv_hplip_3_26_4.zip "$ASSETS/"
echo "pack written to $ASSETS/pkg_drv_hplip_3_26_4.zip"
