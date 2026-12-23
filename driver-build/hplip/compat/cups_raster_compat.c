/* Minimal libcups raster reader for splix on Android.
 * Ported from OpenPrinting CUPS cups/raster-stream.c (the v1 raw and v2
 * modified-PackBits paths); same wire format our Kotlin producer writes.
 * Magic constants are the big-endian-on-disk values ("RaSt"/"RaS2"). */
#include "cups/raster.h"
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define HEADER_SIZE 1796
#define HEADER_SIZE_V1 1444
#define SWAP_WORDS 81 /* words from AdvanceDistance onward, per libcups */

struct _cups_raster_s {
  int fd;
  unsigned sync;
  int compressed;
  int swapped;
  cups_page_header2_t header;
  unsigned remaining;   /* rows left in current page */
  int count;            /* repeats of the current buffered row */
  unsigned bpp;         /* bytes per pixel (color unit) for the codec */
  unsigned char *pixels;   /* one decoded line */
  unsigned char *pcurrent; /* cursor inside pixels */
  unsigned char *pend;     /* pixels + lineBytes */
  unsigned char input[8192];
  size_t input_len;
  size_t input_ix;
};

static unsigned get_be32(const unsigned char *p) {
  return ((unsigned)p[0] << 24) | ((unsigned)p[1] << 16) | ((unsigned)p[2] << 8) | (unsigned)p[3];
}

static ssize_t read_fd(unsigned char *buf, size_t len, void *ctx) {
  int fd;
  memcpy(&fd, ctx, sizeof(fd));
  return read(fd, buf, len);
}

static int ras_fill(cups_raster_t *r, size_t len, unsigned char *dest) {
  size_t done = 0;
  while (done < len) {
    if (r->input_ix < r->input_len) {
      size_t take = r->input_len - r->input_ix;
      if (take > len - done) take = len - done;
      memcpy(dest + done, r->input + r->input_ix, take);
      r->input_ix += take;
      done += take;
      continue;
    }
    ssize_t n = read_fd(r->input, sizeof(r->input), &r->fd);
    if (n <= 0) return 0;
    r->input_len = (size_t)n;
    r->input_ix = 0;
  }
  return 1;
}

static int ras_read_byte(cups_raster_t *r, unsigned char *b) {
  return ras_fill(r, 1, b);
}

static void swap_words(unsigned *words) {
  for (int i = 0; i < SWAP_WORDS; i++) {
    unsigned v = words[i];
    words[i] = ((v & 0xff) << 24) | ((v & 0xff00) << 8) | ((v & 0xff0000) >> 8) | ((v & 0xff000000) >> 24);
  }
}

static int ras_update(cups_raster_t *r) {
  if (r->header.cupsNumColors == 0) {
    switch (r->header.cupsColorSpace) {
      case CUPS_CSPACE_W:
      case CUPS_CSPACE_K:
      case CUPS_CSPACE_SW:
        r->header.cupsNumColors = 1;
        break;
      case CUPS_CSPACE_RGB:
      case CUPS_CSPACE_SRGB:
        r->header.cupsNumColors = 3;
        break;
      case CUPS_CSPACE_RGBW:
      case CUPS_CSPACE_CMYK:
        r->header.cupsNumColors = 4;
        break;
      default:
        r->header.cupsNumColors = 0;
        return 0;
    }
  }
  r->bpp = r->header.cupsColorOrder == CUPS_ORDER_CHUNKED
      ? (r->header.cupsBitsPerPixel + 7) / 8
      : (r->header.cupsBitsPerColor + 7) / 8;
  if (r->bpp == 0) r->bpp = 1;
  r->remaining = r->header.cupsColorOrder == CUPS_ORDER_PLANAR
      ? r->header.cupsHeight * r->header.cupsNumColors
      : r->header.cupsHeight;
  if (r->header.cupsNumColors > 15) return 0;
  if (r->header.cupsBitsPerColor != 1 && r->header.cupsBitsPerColor != 2 &&
      r->header.cupsBitsPerColor != 4 && r->header.cupsBitsPerColor != 8 &&
      r->header.cupsBitsPerColor != 16) return 0;
  if ((r->header.cupsColorOrder != CUPS_ORDER_CHUNKED &&
       r->header.cupsBitsPerPixel != r->header.cupsBitsPerColor) ||
      (r->header.cupsColorOrder == CUPS_ORDER_CHUNKED &&
       r->header.cupsBitsPerPixel != r->header.cupsBitsPerColor * r->header.cupsNumColors)) return 0;
  unsigned bytesPerLine = (r->header.cupsWidth * r->header.cupsBitsPerPixel + 7) / 8;
  if (r->header.cupsColorOrder == CUPS_ORDER_BANDED) bytesPerLine *= r->header.cupsNumColors;
  if (r->header.cupsBytesPerLine == 0 || r->header.cupsBytesPerLine != bytesPerLine) return 0;
  if (r->header.cupsWidth == 0 || r->header.cupsHeight == 0) return 0;
  if (r->header.HWResolution[0] == 0 || r->header.HWResolution[1] == 0) return 0;
  free(r->pixels);
  r->pixels = calloc(r->header.cupsBytesPerLine, 1);
  if (!r->pixels) return 0;
  r->pcurrent = r->pixels;
  r->pend = r->pixels + r->header.cupsBytesPerLine;
  r->count = 0;
  return 1;
}

cups_raster_t *cupsRasterOpen(int fd, int mode) {
  (void)mode;
  cups_raster_t *r = calloc(1, sizeof(cups_raster_t));
  if (!r) return NULL;
  r->fd = fd;
  unsigned char magic[4];
  if (!ras_fill(r, 4, magic)) { free(r); return NULL; }
  unsigned sync = get_be32(magic);
  /* Accept RaSt (raw) and RaS2 (run-length); reject anything else. */
  if (sync != CUPS_RASTER_SYNCv1 && sync != CUPS_RASTER_SYNCv2) {
    free(r);
    return NULL;
  }
  r->sync = sync;
  r->compressed = sync == CUPS_RASTER_SYNCv2;
  return r;
}

/* Reads either wire header, byte-swaps the integer region, and copies the
 * common v1 prefix into the caller's cups_page_header_t. */
int cupsRasterReadHeader(cups_raster_t *r, cups_page_header_t *h) {
  if (!r || !h) return 0;
  memset(&r->header, 0, sizeof(r->header));
  size_t wire = r->sync == CUPS_RASTER_SYNCv1 ? HEADER_SIZE_V1 : HEADER_SIZE;
  if (!ras_fill(r, wire, (unsigned char *)&r->header)) return 0;
  swap_words((unsigned *)((char *)&r->header + 256));
  memcpy(h, &r->header, sizeof(*h));
  return ras_update(r);
}

int cupsRasterReadHeader2(cups_raster_t *r, cups_page_header2_t *h) {
  if (!r || !h) return 0;
  memset(&r->header, 0, sizeof(r->header));
  if (!ras_fill(r, HEADER_SIZE, (unsigned char *)&r->header)) return 0;
  swap_words((unsigned *)((char *)&r->header + 256));
  memcpy(h, &r->header, sizeof(*h));
  return ras_update(r);
}

/* Decodes one repeat group into r->pixels; sets r->count to the repeat count. */
static int decode_row_group(cups_raster_t *r) {
  unsigned char byte;
  if (!ras_read_byte(r, &byte)) return 0;
  r->count = (unsigned)byte + 1;
  unsigned char *temp = r->pixels;
  int bytes = (int)r->header.cupsBytesPerLine;
  while (bytes > 0) {
    if (!ras_read_byte(r, &byte)) return 0;
    if (byte == 128) {
      int fill = (r->header.cupsColorSpace == CUPS_CSPACE_W || r->header.cupsColorSpace == CUPS_CSPACE_RGB ||
                  r->header.cupsColorSpace == CUPS_CSPACE_SW || r->header.cupsColorSpace == CUPS_CSPACE_SRGB ||
                  r->header.cupsColorSpace == CUPS_CSPACE_RGBW)
          ? 0xff : 0x00;
      memset(temp, fill, (size_t)bytes);
      bytes = 0;
    } else if (byte & 128) {
      unsigned count = (unsigned)(257 - byte) * r->bpp;
      if (count > (unsigned)bytes) count = (unsigned)bytes;
      if (!ras_fill(r, count, temp)) return 0;
      temp += count;
      bytes -= (int)count;
    } else {
      unsigned count = ((unsigned)byte + 1) * r->bpp;
      if (count > (unsigned)bytes) count = (unsigned)bytes;
      if (count < r->bpp) break;
      bytes -= (int)count;
      if (!ras_fill(r, r->bpp, temp)) return 0;
      temp += r->bpp;
      count -= r->bpp;
      while (count > 0) {
        memcpy(temp, temp - r->bpp, r->bpp);
        temp += r->bpp;
        count -= r->bpp;
      }
    }
  }
  return 1;
}

unsigned cupsRasterReadPixels(cups_raster_t *r, unsigned char *p, unsigned len) {
  if (!r || r->remaining == 0 || r->header.cupsBytesPerLine == 0 || len < r->header.cupsBytesPerLine) return 0;
  unsigned lineBytes = r->header.cupsBytesPerLine;
  unsigned lines = len / lineBytes;
  if (lines > r->remaining) lines = r->remaining;
  unsigned wanted = lines * lineBytes;

  unsigned char *ptr = p;
  unsigned left = wanted;
  while (left > 0 && r->remaining > 0) {
    if (r->count == 0) {
      if (!decode_row_group(r)) return 0;
      r->pcurrent = r->pixels;
    }
    unsigned avail = (unsigned)(r->pend - r->pcurrent);
    unsigned n = left < avail ? left : avail;
    memcpy(ptr, r->pcurrent, n);
    ptr += n;
    left -= n;
    r->pcurrent += n;
    if (r->pcurrent >= r->pend) {
      /* One repeat of the group consumed. */
      r->pcurrent = r->pixels;
      if (r->count > 0) r->count--;
      r->remaining--;
    }
  }
  return wanted;
}

void cupsRasterClose(cups_raster_t *r) {
  if (!r) return;
  free(r->pixels);
  free(r);
}
