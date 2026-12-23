/* Minimal cups/raster.h surface for splix on Android.
 * Wire format matches libcups raster-stream.c (v1 "RaSt" raw and v2 "RaS2"
 * run-length); magic constants are the big-endian-on-disk values. */
#ifndef CUPS_RASTER_COMPAT_H
#define CUPS_RASTER_COMPAT_H

#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <unistd.h>

typedef unsigned cups_bool_t;
typedef unsigned cups_adv_t;
typedef unsigned cups_cut_t;
typedef unsigned cups_jog_t;
typedef unsigned cups_edge_t;
typedef unsigned cups_orient_t;
typedef unsigned cups_order_t;
typedef unsigned cups_cspace_t;

#define CUPS_FALSE 0
#define CUPS_TRUE 1
#define CUPS_RASTER_READ 0
#define CUPS_RASTER_SYNCv1 0x52615374 /* "RaSt" big-endian on disk */
#define CUPS_RASTER_SYNCv2 0x52615332 /* "RaS2" big-endian on disk */
#define CUPS_ORDER_CHUNKED 0
#define CUPS_ORDER_BANDED 1
#define CUPS_ORDER_PLANAR 2
#define CUPS_CSPACE_W 0
#define CUPS_CSPACE_RGB 1
#define CUPS_CSPACE_K 3
#define CUPS_CSPACE_CMYK 6
#define CUPS_CSPACE_RGBW 17
#define CUPS_CSPACE_SW 18
#define CUPS_CSPACE_SRGB 19

/* CUPS raster v1 page header: the common prefix of the on-disk header
 * (offsets verified against the app's CupsRasterWriter encoder:
 * Duplex@272, HWResolution@276, Margins@312, NumCopies@340, PageSize@352,
 * cupsWidth@372, cupsBytesPerLine@392, cupsColorSpace@400, ...). */
typedef struct
{
  char MediaClass[64];
  char MediaColor[64];
  char MediaType[64];
  char OutputType[64];
  unsigned AdvanceDistance;
  cups_adv_t AdvanceMedia;
  cups_bool_t Collate;
  cups_cut_t CutMedia;
  cups_bool_t Duplex;
  unsigned HWResolution[2];
  unsigned ImagingBoundingBox[4];
  cups_bool_t InsertSheet;
  cups_jog_t Jog;
  cups_edge_t LeadingEdge;
  unsigned Margins[2];
  cups_bool_t ManualFeed;
  unsigned MediaPosition;
  unsigned MediaWeight;
  cups_bool_t MirrorPrint;
  cups_bool_t NegativePrint;
  unsigned NumCopies;
  cups_orient_t Orientation;
  cups_bool_t OutputFaceUp;
  unsigned PageSize[2];
  cups_bool_t Separations;
  cups_bool_t TraySwitch;
  cups_bool_t Tumble;
  unsigned cupsWidth;
  unsigned cupsHeight;
  unsigned cupsMediaType;
  unsigned cupsBitsPerColor;
  unsigned cupsBitsPerPixel;
  unsigned cupsBytesPerLine;
  cups_order_t cupsColorOrder;
  cups_cspace_t cupsColorSpace;
  unsigned cupsCompression;
  unsigned cupsRowCount;
  unsigned cupsRowFeed;
  unsigned cupsRowStep;
} cups_page_header_t;

/* v2 header: identical prefix, then the v2 extensions. */
typedef struct
{
  char MediaClass[64];
  char MediaColor[64];
  char MediaType[64];
  char OutputType[64];
  unsigned AdvanceDistance;
  cups_adv_t AdvanceMedia;
  cups_bool_t Collate;
  cups_cut_t CutMedia;
  cups_bool_t Duplex;
  unsigned HWResolution[2];
  unsigned ImagingBoundingBox[4];
  cups_bool_t InsertSheet;
  cups_jog_t Jog;
  cups_edge_t LeadingEdge;
  unsigned Margins[2];
  cups_bool_t ManualFeed;
  unsigned MediaPosition;
  unsigned MediaWeight;
  cups_bool_t MirrorPrint;
  cups_bool_t NegativePrint;
  unsigned NumCopies;
  cups_orient_t Orientation;
  cups_bool_t OutputFaceUp;
  unsigned PageSize[2];
  cups_bool_t Separations;
  cups_bool_t TraySwitch;
  cups_bool_t Tumble;
  unsigned cupsWidth;
  unsigned cupsHeight;
  unsigned cupsMediaType;
  unsigned cupsBitsPerColor;
  unsigned cupsBitsPerPixel;
  unsigned cupsBytesPerLine;
  cups_order_t cupsColorOrder;
  cups_cspace_t cupsColorSpace;
  unsigned cupsCompression;
  unsigned cupsRowCount;
  unsigned cupsRowFeed;
  unsigned cupsRowStep;
  unsigned cupsNumColors;
  float cupsBorderlessScalingFactor;
  float cupsPageSize[2];
  float cupsImagingBBox[4];
  unsigned cupsInteger[16];
  float cupsReal[16];
  char cupsString[16][64];
  char cupsMarkerType[64];
  char cupsRenderingIntent[64];
  char cupsPageSizeName[64];
} cups_page_header2_t;

typedef struct _cups_raster_s cups_raster_t;

#ifdef __cplusplus
extern "C" {
#endif

cups_raster_t *cupsRasterOpen(int fd, int mode);
int cupsRasterReadHeader(cups_raster_t *r, cups_page_header_t *h);
int cupsRasterReadHeader2(cups_raster_t *r, cups_page_header2_t *h);
unsigned cupsRasterReadPixels(cups_raster_t *r, unsigned char *p, unsigned len);
void cupsRasterClose(cups_raster_t *r);

#ifdef __cplusplus
}
#endif

#endif /* CUPS_RASTER_COMPAT_H */
