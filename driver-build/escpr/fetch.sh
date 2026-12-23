#!/bin/sh
# Fetches the pristine epson-inkjet-printer-escpr 1.8.10 source (Debian orig
# tarball, GPL-2.0+). Usage: ./fetch.sh [dest-dir]
set -e
DEST=${1:-src}
mkdir -p "$DEST"
cd "$DEST"
curl -sL -o escpr_1.8.10.orig.tar.gz \
  http://deb.debian.org/debian/pool/main/e/epson-inkjet-printer-escpr/epson-inkjet-printer-escpr_1.8.10.orig.tar.gz
tar xzf escpr_1.8.10.orig.tar.gz
echo "fetched epson-inkjet-printer-escpr 1.8.10 into $DEST"
