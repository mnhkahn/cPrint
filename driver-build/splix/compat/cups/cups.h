/* Minimal cups/cups.h surface for splix on Android: option parsing only. */
#ifndef CUPS_CUPS_COMPAT_H
#define CUPS_CUPS_COMPAT_H

#include <string.h>
#include <unistd.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct cups_option_s
{
  char *name;
  char *value;
} cups_option_t;

int cupsParseOptions(const char *options, int num_options, cups_option_t **options_out);
void cupsFreeOptions(int num_options, cups_option_t *options);

#ifdef __cplusplus
}
#endif

#endif /* CUPS_CUPS_COMPAT_H */
