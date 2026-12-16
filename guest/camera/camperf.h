// SPDX-License-Identifier: GPL-3.0-or-later

// Diagnostic timing log for the guest camera pipeline: one line per preview frame,
// appended to a file under the guest's private var/tmp so it can be pulled from the
// host without enabling the kernel's trap trace.
#ifndef IDROID_CAMPERF_H
#define IDROID_CAMPERF_H

#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>

static inline int camperf_fd(void) {
  static int fd = -2;
  // Per-frame logging is opt-in from the Android app's developer diagnostics switch;
  // the flag lives in the guest's persistent Media directory so it survives a boot.
  if (access("/private/var/mobile/Media/iDroidCameraPerf", F_OK) != 0) return -1;
  if (fd == -2) {
    fd = open("/private/var/tmp/camperf.log", O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0666);
    if (fd < 0)
      fd = open("/tmp/camperf.log", O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0666);
  }
  return fd;
}

// Monotonic nanoseconds; on Linux this is the same CLOCK_MONOTONIC the Android
// Camera2 sensor timestamps (CLOCK_BOOTTIME) use while the host is awake.
static inline long long camperf_ns(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (long long)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static inline void camperf(const char* fmt, ...) {
  int fd = camperf_fd();
  if (fd < 0) return;
  char buf[320];
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(buf, sizeof buf, fmt, ap);
  va_end(ap);
  if (n <= 0) return;
  if (n > (int)sizeof buf - 2) n = (int)sizeof buf - 2;
  if (buf[n - 1] != '\n') buf[n++] = '\n';
  ssize_t ignored = write(fd, buf, (size_t)n);
  (void)ignored;
}

static inline double camperf_ms(long long ns) { return (double)ns / 1000000.0; }

#endif
