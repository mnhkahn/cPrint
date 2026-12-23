/* Minimal libppd subset for splix on Android.
 * Implements exactly the API splix exercises (ppdfile.cpp, request.cpp,
 * printer.cpp): ppdOpenFile/ppdMarkDefaults/ppdFindMarkedChoice/ppdFindAttr/
 * ppdPageSize/ppdClose plus cupsParseOptions/cupsMarkOptions/cupsFreeOptions.
 * Parsing rules mirror the PPD 4.3 grammar used by the upstream splix PPDs
 * (ppdc output): single-line values, quoted strings, OpenUI and CloseUI
 * blocks, Default-keyword defaults, PaperDimension and ImageableArea tables. */
#include "cups/ppd.h"
#include "cups/cups.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct line_buf_s {
  char *data;
  size_t len, cap;
} line_buf_t;

static void lb_init(line_buf_t *lb) { lb->data = NULL; lb->len = 0; lb->cap = 0; }

static void lb_free(line_buf_t *lb) { free(lb->data); lb->data = NULL; lb->len = lb->cap = 0; }

static int lb_reserve(line_buf_t *lb, size_t need) {
  if (lb->len + need + 1 <= lb->cap) return 1;
  size_t cap = lb->cap ? lb->cap : 512;
  while (cap < lb->len + need + 1) cap *= 2;
  char *p = realloc(lb->data, cap);
  if (!p) return 0;
  lb->data = p;
  lb->cap = cap;
  return 1;
}

static int lb_append(line_buf_t *lb, const char *s, size_t n) {
  if (!lb_reserve(lb, n)) return 0;
  memcpy(lb->data + lb->len, s, n);
  lb->len += n;
  lb->data[lb->len] = 0;
  return 1;
}

static char *dup_range(const char *s, size_t n) {
  char *p = malloc(n + 1);
  if (!p) return NULL;
  memcpy(p, s, n);
  p[n] = 0;
  return p;
}

static char *trim(char *s) {
  while (*s == ' ' || *s == '\t') s++;
  size_t n = strlen(s);
  while (n > 0 && (s[n - 1] == ' ' || s[n - 1] == '\t' || s[n - 1] == '\r')) n--;
  s[n] = 0;
  return s;
}

/* Strips one pair of surrounding double quotes, in place. */
static char *unquote(char *s) {
  s = trim(s);
  size_t n = strlen(s);
  if (n >= 2 && s[0] == '"' && s[n - 1] == '"') {
    s[n - 1] = 0;
    return s + 1;
  }
  return s;
}

static ppd_attr_t *attr_new(const char *name, size_t name_len, const char *spec, size_t spec_len, char *value) {
  ppd_attr_t *a = calloc(1, sizeof(ppd_attr_t));
  if (!a) return NULL;
  a->name = dup_range(name, name_len);
  a->spec = spec_len ? dup_range(spec, spec_len) : NULL;
  a->value = value ? strdup(value) : NULL;
  return a;
}

static ppd_choice_t *choice_new(const char *name, size_t len) {
  ppd_choice_t *c = calloc(1, sizeof(ppd_choice_t));
  if (!c) return NULL;
  c->choice = dup_range(name, len);
  return c;
}

static ppd_ui_t *ui_find(ppd_file_t *ppd, const char *keyword, size_t len) {
  for (ppd_ui_t *u = ppd->uis; u; u = u->next) {
    if (strlen(u->keyword) == len && !strncmp(u->keyword, keyword, len)) return u;
  }
  return NULL;
}

static ppd_ui_t *ui_add(ppd_file_t *ppd, const char *keyword, size_t len) {
  ppd_ui_t *u = calloc(1, sizeof(ppd_ui_t));
  if (!u) return NULL;
  u->keyword = dup_range(keyword, len);
  u->next = ppd->uis;
  ppd->uis = u;
  return u;
}

ppd_file_t *ppdOpenFile(const char *file) {
  FILE *fp = fopen(file, "r");
  if (!fp) return NULL;
  ppd_file_t *ppd = calloc(1, sizeof(ppd_file_t));
  if (!ppd) { fclose(fp); return NULL; }

  line_buf_t lb;
  lb_init(&lb);
  char raw[8192];
  int open_depth = 0;
  ppd_ui_t *current = NULL;

  while (fgets(raw, sizeof(raw), fp)) {
    size_t n = strlen(raw);
    while (n > 0 && (raw[n - 1] == '\n' || raw[n - 1] == '\r')) raw[--n] = 0;
    lb.len = 0;
    if (!lb_append(&lb, raw, n)) break;
    char *line = lb.data;
    if (line[0] != '*') continue; /* comment/continuation lines are ignored */
    char *p = line + 1;

    if (!strncmp(p, "OpenUI ", 7)) {
      char *kw = p + 7;
      while (*kw == ' ') kw++;
      if (*kw == '*') kw++;
      size_t len = strcspn(kw, "/: ");
      current = ui_add(ppd, kw, len);
      open_depth++;
      continue;
    }
    if (!strncmp(p, "CloseUI", 7)) {
      current = NULL;
      open_depth = open_depth > 0 ? open_depth - 1 : 0;
      continue;
    }

    /* keyword[: spec]: value — keyword may carry a specifier and/or translation. */
    char *kw_start = p;
    size_t kw_len = strcspn(p, " :/\t");
    char *after_kw = p + kw_len;
    char *spec_start = NULL;
    size_t spec_len = 0;
    if (*after_kw == ' ' || *after_kw == '\t') {
      char *q = after_kw;
      while (*q == ' ' || *q == '\t') q++;
      if (*q && *q != ':' ) {
        spec_start = q;
        spec_len = strcspn(q, " :/");
        after_kw = q + spec_len;
      }
    }
    char *colon = strchr(after_kw, ':');
    if (!colon) continue;
    char *value = unquote(colon + 1);

    if (current) {
      /* Inside an OpenUI block: option choices and the group default. */
      if (kw_len > 7 && !strncmp(kw_start, "Default", 7) &&
          strlen(current->keyword) == kw_len - 7 &&
          !strncmp(current->keyword, kw_start + 7, kw_len - 7)) {
        free(current->defchoice);
        current->defchoice = strdup(value);
        continue;
      }
      if (kw_len == strlen(current->keyword) &&
          !strncmp(kw_start, current->keyword, kw_len)) {
        /* *PageSize A4/A4: "" — the choice code is the specifier word. */
        if (!spec_start || spec_len == 0) continue;
        ppd_choice_t *c = choice_new(spec_start, spec_len);
        if (!c) continue;
        c->next = current->choices;
        current->choices = c;
        continue;
      }
      /* Unknown keyword inside a UI block: treat as attribute for safety. */
    }

    if (kw_len == 14 && !strncmp(kw_start, "PaperDimension", 14) && spec_start) {
      ppd_size_t *s = calloc(1, sizeof(ppd_size_t));
      char *name_end = spec_start;
      while (*name_end && *name_end != '/' && *name_end != ' ') name_end++;
      s->name = dup_range(spec_start, name_end - spec_start);
      float w = 0, l = 0;
      sscanf(value, "%f %f", &w, &l);
      s->width = w;
      s->length = l;
      s->next = ppd->sizes;
      ppd->sizes = s;
      continue;
    }
    if (kw_len == 13 && !strncmp(kw_start, "ImageableArea", 13) && spec_start && ppd->sizes) {
      char *name_end = spec_start;
      while (*name_end && *name_end != '/' && *name_end != ' ') name_end++;
      size_t len = (size_t)(name_end - spec_start);
      for (ppd_size_t *s = ppd->sizes; s; s = s->next) {
        if (strlen(s->name) == len && !strncmp(s->name, spec_start, len)) {
          float l = 0, b = 0, r = 0, t = 0;
          if (sscanf(value, "%f %f %f %f", &l, &b, &r, &t) == 4) {
            s->left = l; s->bottom = b; s->right = r; s->top = t;
          }
          break;
        }
      }
      continue;
    }

    ppd_attr_t *a = attr_new(kw_start, kw_len, spec_start, spec_len, value);
    if (!a) continue;
    a->next = ppd->attrs;
    ppd->attrs = a;
  }

  /* Lists were built in reverse; reverse them for stable, spec-like order. */
  ppd_ui_t *ru = NULL;
  for (ppd_ui_t *u = ppd->uis; u;) {
    ppd_ui_t *nx = u->next;
    u->next = ru;
    ru = u;
    u = nx;
  }
  ppd->uis = ru;
  ppd_attr_t *ra = NULL;
  for (ppd_attr_t *a = ppd->attrs; a;) {
    ppd_attr_t *nx = a->next;
    a->next = ra;
    ra = a;
    a = nx;
  }
  ppd->attrs = ra;
  ppd_size_t *rs = NULL;
  for (ppd_size_t *s = ppd->sizes; s;) {
    ppd_size_t *nx = s->next;
    s->next = rs;
    rs = s;
    s = nx;
  }
  ppd->sizes = rs;
  for (ppd_ui_t *u = ppd->uis; u; u = u->next) {
    ppd_choice_t *rc = NULL;
    for (ppd_choice_t *c = u->choices; c;) {
      ppd_choice_t *nx = c->next;
      c->next = rc;
      rc = c;
      c = nx;
    }
    u->choices = rc;
  }

  lb_free(&lb);
  fclose(fp);
  (void)open_depth;
  return ppd;
}

void ppdClose(ppd_file_t *ppd) {
  if (!ppd) return;
  for (ppd_ui_t *u = ppd->uis; u;) {
    ppd_ui_t *nu = u->next;
    for (ppd_choice_t *c = u->choices; c;) {
      ppd_choice_t *nc = c->next;
      free(c->choice);
      free(c);
      c = nc;
    }
    free(u->keyword);
    free(u->defchoice);
    free(u);
    u = nu;
  }
  for (ppd_attr_t *a = ppd->attrs; a;) {
    ppd_attr_t *na = a->next;
    free(a->name);
    free(a->spec);
    free(a->value);
    free(a);
    a = na;
  }
  for (ppd_size_t *s = ppd->sizes; s;) {
    ppd_size_t *ns = s->next;
    free(s->name);
    free(s);
    s = ns;
  }
  free(ppd);
}

void ppdMarkDefaults(ppd_file_t *ppd) {
  if (!ppd) return;
  for (ppd_ui_t *u = ppd->uis; u; u = u->next) {
    if (!u->defchoice) continue;
    for (ppd_choice_t *c = u->choices; c; c = c->next) {
      if (!strcmp(c->choice, u->defchoice)) {
        u->marked = c;
        break;
      }
    }
  }
}

ppd_choice_t *ppdFindMarkedChoice(ppd_file_t *ppd, const char *keyword) {
  if (!ppd) return NULL;
  ppd_ui_t *u = ui_find(ppd, keyword, strlen(keyword));
  return u ? u->marked : NULL;
}

ppd_attr_t *ppdFindAttr(ppd_file_t *ppd, const char *name, const char *spec) {
  if (!ppd || !name) return NULL;
  for (ppd_attr_t *a = ppd->attrs; a; a = a->next) {
    if (strcmp(a->name, name)) continue;
    if (spec) {
      if (a->spec && !strcmp(a->spec, spec)) return a;
    } else if (!a->spec) {
      return a;
    }
  }
  return NULL;
}

ppd_size_t *ppdPageSize(ppd_file_t *ppd, const char *name) {
  if (!ppd || !name) return NULL;
  for (ppd_size_t *s = ppd->sizes; s; s = s->next) {
    if (!strcmp(s->name, name)) return s;
  }
  return NULL;
}

/* ---------- cups option handling ---------- */

int cupsParseOptions(const char *options, int num_options, cups_option_t **options_out) {
  if (options_out) *options_out = NULL;
  if (!options || !options_out) return 0;
  int count = num_options;
  cups_option_t *opts = NULL;
  if (count > 0) {
    opts = calloc((size_t)count, sizeof(cups_option_t));
    if (!opts) return 0;
    /* existing entries are owned by the caller; extend in place is not needed here */
    free(opts);
    opts = NULL;
    count = 0;
  }
  const char *p = options;
  while (*p) {
    while (*p == ' ' || *p == '\t') p++;
    if (!*p) break;
    const char *start = p;
    while (*p && *p != ' ' && *p != '\t') p++;
    size_t n = (size_t)(p - start);
    char *pair = dup_range(start, n);
    if (!pair) break;
    char *eq = strchr(pair, '=');
    cups_option_t *tmp = realloc(opts, sizeof(cups_option_t) * (size_t)(count + 1));
    if (!tmp) { free(pair); break; }
    opts = tmp;
    if (eq) {
      *eq = 0;
      opts[count].name = strdup(pair);
      opts[count].value = strdup(eq + 1);
    } else {
      opts[count].name = strdup(pair);
      opts[count].value = strdup("");
    }
    count++;
    free(pair);
  }
  *options_out = opts;
  return count;
}

void cupsFreeOptions(int num_options, cups_option_t *options) {
  if (num_options <= 0 || !options) return;
  for (int i = 0; i < num_options; i++) {
    free(options[i].name);
    free(options[i].value);
  }
  free(options);
}

int cupsMarkOptions(ppd_file_t *ppd, int num_options, cups_option_t *options) {
  if (!ppd || num_options <= 0 || !options) return 0;
  for (int i = 0; i < num_options; i++) {
    ppd_ui_t *u = ui_find(ppd, options[i].name, strlen(options[i].name));
    if (!u || !options[i].value) continue;
    for (ppd_choice_t *c = u->choices; c; c = c->next) {
      if (!strcmp(c->choice, options[i].value)) {
        u->marked = c;
        break;
      }
    }
  }
  return 0;
}
