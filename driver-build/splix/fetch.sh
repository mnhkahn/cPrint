#!/bin/sh
# Fetches the pristine splix source (OpenPrinting git master, GPL-2.0+) and
# generates the PPD set from the .drv sources with ppdc.
# Usage: ./fetch.sh [dest-dir]
set -e
DEST=${1:-src}
REVISION=5e1d28fdf03b27bac2fe01f0f8bdab8be1b8e516

mkdir -p "$DEST"
cd "$DEST"
git init -q splix
cd splix
git remote add origin https://github.com/OpenPrinting/splix.git || true
git fetch -q --depth 1 origin "$REVISION"
git checkout -q FETCH_HEAD

# Generate the PPDs from the .drv sources (compile.sh expands #import, ppdc compiles).
mkdir -p ../ppd_generated
cd ppd
for drv in samsung.drv.in dell.drv.in hp.drv.in lexmark.drv.in xerox.drv.in toshiba.drv.in output.drv; do
  sh ./compile.sh "$drv" -d "$(cd ../.. >/dev/null && pwd)/ppd_generated"
done
cd ..
echo "fetched splix @ $REVISION; $(ls ../ppd_generated | wc -l | tr -d ' ') PPDs generated"
