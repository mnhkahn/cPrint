#!/bin/sh
# Builds libdrvsplixJNI.so for arm64-v8a and x86_64 with the Android NDK,
# packages the app driver pack (rastertoqpdl + self-generated PPDs), and
# copies it into app/src/main/assets/driver/packs/.
#
# Prereqs: Android NDK 27 at $NDK, ppdc (CUPS) on PATH for the PPDs.
set -e
ROOT=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$ROOT/../.." && pwd)
BUILD=${1:-$ROOT/build}
NDK=${NDK:-/Users/mnhkahn/Library/Android/sdk/ndk/27.0.12077973}
BIN=$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin
SRC=$BUILD/src/splix
ASSETS=$REPO/app/src/main/assets/driver/packs

rm -rf "$BUILD"
mkdir -p "$BUILD/out/x86_64" "$BUILD/out/arm64-v8a" "$BUILD/out/lib" "$BUILD/pack/data/ppd"

"$ROOT/fetch.sh" "$BUILD/src"

cd "$SRC"
patch -p1 < "$ROOT/patches/rastertoqpdl-main.patch"

COMMON="-fPIC -I include -I $ROOT/compat -DDISABLE_JBIG -DTHREADS=2 -DCACHESIZE=30 -O2 -w"

for pair in "x86_64:x86_64-linux-android28" "arm64-v8a:aarch64-linux-android28"; do
  abi=${pair%%:*}
  tri=${pair##*:}
  "$BIN/$tri-clang" -fPIC -I "$ROOT/compat/cups" -O2 -w -c "$ROOT/compat/cups_raster_compat.c" \
    -o "$BUILD/out/$abi/cups_raster_compat.o"
  "$BIN/$tri-clang" -fPIC -I "$ROOT/compat/cups" -O2 -w -c "$ROOT/compat/ppd_compat.c" \
    -o "$BUILD/out/$abi/ppd_compat.o"
  "$BIN/$tri-clang" -fPIC -c "$ROOT/jni/drv_splix_jni.c" -o "$BUILD/out/$abi/drv_splix_jni.o"
  for f in src/*.cpp; do
    base=$(basename "$f" .cpp)
    [ "$base" = "pstoqpdl" ] && continue # PostScript route filter, not used on USB
    "$BIN/$tri-clang++" $COMMON -c "$f" -o "$BUILD/out/$abi/$base.o"
  done
  "$BIN/$tri-clang++" -shared -o "$BUILD/out/lib/libdrvsplixJNI_$abi.so" "$BUILD/out/$abi/"*.o \
    -static-libstdc++ -lc++_static -lc++abi -llog
  echo "linked $abi"
done

mkdir -p "$BUILD/pack/stage_x86" "$BUILD/pack/stage_arm"
cp "$BUILD/out/lib/libdrvsplixJNI_x86_64.so" "$BUILD/pack/stage_x86/libdrvsplixJNI.so"
cp "$BUILD/out/lib/libdrvsplixJNI_arm64-v8a.so" "$BUILD/pack/stage_arm/libdrvsplixJNI.so"
cp "$BUILD/src/ppd_generated/"*.ppd "$BUILD/pack/data/ppd/"
# Family-grouped PPDs shipped by earlier splix snapshots but absent from
# current .drv defs ("ML-191x 252x" style). GPL-2.0+ text data; kept so the
# catalog still covers those printers. See README.md.
cp "$ROOT/extra_ppd/"*.ppd "$BUILD/pack/data/ppd/"

cd "$BUILD/pack"
export COPYFILE_DISABLE=1
tar --no-xattrs -cJf exec_x86_64.txz -C stage_x86 libdrvsplixJNI.so
tar --no-xattrs -cJf exec_arm_64.txz -C stage_arm libdrvsplixJNI.so
tar --no-xattrs -cJf data.txz -C data ppd
COPYFILE_DISABLE=1 zip -q pkg_drv_splix_2_0_0.zip exec_x86_64.txz exec_arm_64.txz data.txz

mkdir -p "$ASSETS"
cp pkg_drv_splix_2_0_0.zip "$ASSETS/"
echo "pack written to $ASSETS/pkg_drv_splix_2_0_0.zip"
