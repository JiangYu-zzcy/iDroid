// SPDX-License-Identifier: GPL-3.0-or-later

// idroid-hostd's main: starts every module (hostd.h) and serves their queue.
#include "hostd.h"

#include <dlfcn.h>
#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

enum { kMaxModules = 16 };
static const IDHostModule* g_modules[kMaxModules];
static int g_count;

void idhost_register(const IDHostModule* module) {
  if (g_count < kMaxModules) g_modules[g_count++] = module;
}

void idhost_log(const char* module, const char* format, ...) {
  va_list ap;
  va_start(ap, format);
  fprintf(stderr, "idroid-hostd: %s: ", module);
  vfprintf(stderr, format, ap);
  fputc('\n', stderr);
  va_end(ap);
}

static void path_of(const char* name, char* out, size_t size) { snprintf(out, size, "%s/%s", kIDHostDir, name); }

bool idhost_write_bytes(const char* name, const void* bytes, size_t size) {
  char path[256], fresh[272];
  path_of(name, path, sizeof path);
  snprintf(fresh, sizeof fresh, "%s.new", path);
  FILE* f = fopen(fresh, "w");
  if (!f) return false;
  bool ok = fwrite(bytes, 1, size, f) == size;
  if (fclose(f) != 0) ok = false;
  if (ok && rename(fresh, path) != 0) ok = false;
  if (!ok) {
    int e = errno;
    unlink(fresh);
    errno = e;
  }
  chmod(path, 0644);
  return ok;
}

bool idhost_write(const char* name, const char* text) { return idhost_write_bytes(name, text, strlen(text)); }

bool idhost_read(const char* name, char* buf, size_t size) {
  char path[256];
  path_of(name, path, sizeof path);
  FILE* f = fopen(path, "r");
  if (!f) return false;
  size_t n = fread(buf, 1, size - 1, f);
  fclose(f);
  buf[n] = 0;
  return n > 0;
}

// A thread of its own that sleeps, then runs tick on the queue: not a dispatch timer source.
// On a device (Galaxy S24 Ultra) no dispatch timer of this daemon ever fired: every module
// that polled stayed at "starting", while BulletinBoard's callbacks came. usleep works.
void idhost_every(dispatch_queue_t queue, double interval, void (^tick)(void)) {
  static int ticking;
  useconds_t us = (useconds_t)(interval * 1e6);
  [NSThread detachNewThreadWithBlock:^{
    for (bool first = true;; first = false) {
      dispatch_sync(queue, ^{
        @autoreleasepool {
          tick();
        }
      });
      if (first && __sync_fetch_and_add(&ticking, 1) == 0) fprintf(stderr, "idroid-hostd: polling\n");
      usleep(us);
    }
  }];
}

void idhost_watch(dispatch_queue_t queue, const char* name, double interval, void (^changed)(const char* text)) {
  char full[256];
  path_of(name, full, sizeof full);
  const char* path = strdup(full);  // the watch lives as long as the daemon
  const char* file = strdup(name);
  __block struct timespec seen = {0, 0};
  __block off_t seen_size = -1;
  idhost_every(queue, interval, ^{
    struct stat st;
    if (stat(path, &st) != 0) return;
    if (st.st_mtimespec.tv_sec == seen.tv_sec && st.st_mtimespec.tv_nsec == seen.tv_nsec && st.st_size == seen_size)
      return;
    seen = st.st_mtimespec;
    seen_size = st.st_size;
    char text[1024];
    if (idhost_read(file, text, sizeof text)) changed(text);
  });
}

bool idhost_is_new(const char* name, const char* text) {
  char applied[96], last[1024];
  snprintf(applied, sizeof applied, "%s.applied", name);
  return !idhost_read(applied, last, sizeof last) || strcmp(last, text) != 0;
}

void idhost_applied(const char* name, const char* text) {
  char applied[96];
  snprintf(applied, sizeof applied, "%s.applied", name);
  if (!idhost_write(applied, text)) idhost_log("hostd", "cannot write %s", applied);
}

void* idhost_framework(const char* module, const char* name) {
  char path[256];
  snprintf(path, sizeof path, "/System/Library/PrivateFrameworks/%s.framework/%s", name, name);
  void* h = dlopen(path, RTLD_NOW);
  if (!h) {
    snprintf(path, sizeof path, "/System/Library/Frameworks/%s.framework/%s", name, name);
    h = dlopen(path, RTLD_NOW);
  }
  if (!h) idhost_log(module, "no %s: %s", name, dlerror());
  return h;
}

int main(void) {
  @autoreleasepool {
    mkdir(kIDHostDir, 0755);
    dispatch_queue_t q = dispatch_queue_create("dev.idroid.hostd", DISPATCH_QUEUE_SERIAL);
    fprintf(stderr, "idroid-hostd: %d module(s)\n", g_count);
    for (int i = 0; i < g_count; ++i) {
      const IDHostModule* m = g_modules[i];
      dispatch_async(q, ^{
        @autoreleasepool {
          idhost_log(m->name, "starting");
          m->start(q);
        }
      });
    }
    dispatch_main();
  }
}
