#!/bin/sh
# Fetches the pristine brlaser 6.2.8 source (Debian orig tarball, GPL-2.0+).
# Usage: ./fetch.sh [dest-dir]
set -e
DEST=${1:-src}
mkdir -p "$DEST"
cd "$DEST"
curl -sL -o brlaser_6.2.8.orig.tar.gz \
  http://deb.debian.org/debian/pool/main/b/brlaser/brlaser_6.2.8.orig.tar.gz
tar xzf brlaser_6.2.8.orig.tar.gz
echo "fetched brlaser 6.2.8 into $DEST/brlaser-6.2.8"
