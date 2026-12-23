/* Minimal cups/ppd.h surface for splix on Android.
 * Only the fields splix actually dereferences (ppdfile.cpp/printer.cpp/
 * request.cpp/document.cpp) are represented; everything else is opaque. */
#ifndef CUPS_PPD_COMPAT_H
#define CUPS_PPD_COMPAT_H

#include <string.h>
#include <unistd.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct ppd_choice_s
{
  char *choice; /* option selection code, e.g. "A4", "DuplexNoTumble" */
  struct ppd_choice_s *next;
} ppd_choice_t;

typedef struct ppd_attr_s
{
  char *name;  /* main keyword, e.g. "QPDL", "Manufacturer" */
  char *spec;  /* specifier, e.g. "BandSize" (NULL when none) */
  char *value; /* value text with quotes stripped */
  struct ppd_attr_s *next;
} ppd_attr_t;

typedef struct ppd_size_s
{
  char *name;
  float width, length, left, right, top, bottom;
  struct ppd_size_s *next;
} ppd_size_t;

typedef struct ppd_ui_s
{
  char *keyword; /* OpenUI group name, e.g. "PageSize" */
  ppd_choice_t *choices;
  ppd_choice_t *marked;
  char *defchoice;
  struct ppd_ui_s *next;
} ppd_ui_t;

typedef struct ppd_file_s
{
  ppd_ui_t *uis;
  ppd_attr_t *attrs;
  ppd_size_t *sizes;
} ppd_file_t;

#include "cups.h"

ppd_file_t *ppdOpenFile(const char *file);
void ppdClose(ppd_file_t *ppd);
void ppdMarkDefaults(ppd_file_t *ppd);
ppd_choice_t *ppdFindMarkedChoice(ppd_file_t *ppd, const char *keyword);
ppd_attr_t *ppdFindAttr(ppd_file_t *ppd, const char *name, const char *spec);
ppd_size_t *ppdPageSize(ppd_file_t *ppd, const char *name);
int cupsMarkOptions(ppd_file_t *ppd, int num_options, cups_option_t *options);

#ifdef __cplusplus
}
#endif

#endif /* CUPS_PPD_COMPAT_H */
