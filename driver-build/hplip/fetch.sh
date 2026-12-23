#!/bin/sh
# Fetches the pristine hplip 3.26.4 source (Debian orig tarball, GPL-2.0+/MIT)
# and extracts the parts the hpcups filter needs (prnt, common, ppd/hpcups).
# Usage: ./fetch.sh [dest-dir]
set -e
DEST=${1:-src}
mkdir -p "$DEST"
cd "$DEST"
curl -sL -o hplip_3.26.4.orig.tar.xz \
  http://deb.debian.org/debian/pool/main/h/hplip/hplip_3.26.4+dfsg0.orig.tar.xz
tar xJf hplip_3.26.4.orig.tar.xz hplip-3.26.4+dfsg0/prnt \
                                       hplip-3.26.4+dfsg0/common \
                                       hplip-3.26.4+dfsg0/io/hpmud \
                                       hplip-3.26.4+dfsg0/ppd/hpcups
echo "fetched hplip 3.26.4 into $DEST/hplip-3.26.4+dfsg0"
