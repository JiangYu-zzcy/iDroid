// SPDX-License-Identifier: GPL-3.0-or-later

// iOS's brightness, as this screen's. The slider in Control Center and Settings sets what
// backboardd keeps as the display's brightness; with no backlight behind the firmware it
// goes nowhere, so this module reads it, kPeriod seconds apart, and writes it to kFile when it
// changed:
//   1 SEQ LEVEL
// LEVEL from 0 to 1, as iOS has it (the slider's position); SEQ grows with each. The app
// (Brightness.java) sets its window's brightness to it.
//
// Prefer CoreBrightness' BrightnessSystemClient ("DisplayBrightness"): on a phone the IOKit
// registry needs AppleARMBacklight (fwprep registry) or that property stays empty and
// BKSDisplayBrightnessGetCurrent sticks at 0.5. Fall back to BKS when CoreBrightness has
// nothing. Readings are debounced: a fake backlight can flap 0↔mid for a moment after boot.
#include "hostd.h"

#include <dlfcn.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>

static const char kName[] = "brightness";
static const char kFile[] = "brightness";
static const double kPeriod = 0.1;
static const double kStep = 0.005;  // what counts as a change
static const int kStable = 2;       // identical polls before a new level is published

@interface NSObject (IDroidBrightnessClient)
- (id)copyPropertyForKey:(NSString*)key;
- (id)copyPropertyForKey:(NSString*)key andDisplay:(id)display;
- (BOOL)setProperty:(id)value forKey:(NSString*)key;
@end

typedef float (*GetCurrent)(void);
typedef void (*SetCurrent)(float, int);
static GetCurrent g_get;
static SetCurrent g_set;
static NSObject* g_client;
static id g_display;
static NSString* g_key;
static bool g_looked;
static double g_sent = -1;
static double g_pending = NAN;
static int g_pending_count;
static long long g_seq;
static long long g_session;

static double number_value(id v) {
  if (!v || v == (id)kCFNull) return NAN;
  if ([v isKindOfClass:[NSDictionary class]]) {
    id bright = [(NSDictionary*)v objectForKey:@"Brightness"];
    if (bright) return number_value(bright);
    return NAN;
  }
  if ([v respondsToSelector:@selector(doubleValue)]) {
    double n = [(NSNumber*)v doubleValue];
    if (n > 1.0 && n <= 100.0) n /= 100.0;
    else if (n > 100.0 && n <= 65536.0) n /= 65535.0;
    return n;
  }
  return NAN;
}

static double read_key_display(NSString* key, id display) {
  if (!g_client || !key) return NAN;
  id v = nil;
  if (display && [g_client respondsToSelector:@selector(copyPropertyForKey:andDisplay:)])
    v = [g_client copyPropertyForKey:key andDisplay:display];
  if (!v && [g_client respondsToSelector:@selector(copyPropertyForKey:)]) v = [g_client copyPropertyForKey:key];
  return number_value(v);
}

static double from_client(void) {
  if (!g_client) return NAN;
  if (g_key) return read_key_display(g_key, g_display);
  static NSString* const keys[] = {
      @"DisplayBrightness", @"Brightness", @"SystemBrightness", @"MainDisplayBrightness", nil,
  };
  NSArray* display_tries = @[ [NSNull null], @0, @1, @"0", @"1", @"built-in", @"BuiltIn" ];
  for (int i = 0; keys[i]; ++i) {
    for (id d in display_tries) {
      id display = (d == [NSNull null]) ? nil : d;
      double v = read_key_display(keys[i], display);
      if (!isnan(v)) {
        g_key = keys[i];
        g_display = display;
        idhost_log(kName, "CoreBrightness %s display=%s -> %.3f", [keys[i] UTF8String],
                   display ? [[display description] UTF8String] : "(none)", v);
        return v;
      }
    }
  }
  return NAN;
}

static void publish(double v) {
  if (isnan(v)) return;
  v = v < 0 ? 0 : v > 1 ? 1 : v;
  if (g_sent >= 0 && fabs(v - g_sent) < kStep) {
    g_pending = v;
    g_pending_count = 0;
    return;
  }
  if (!isnan(g_pending) && fabs(v - g_pending) < kStep) g_pending_count++;
  else {
    g_pending = v;
    g_pending_count = 1;
  }
  if (g_pending_count < kStable) return;
  char line[64];
  snprintf(line, sizeof line, "1 %lld %.4f %lld\n", ++g_seq, v, g_session);
  if (!idhost_write(kFile, line)) {
    idhost_log(kName, "cannot write %s", kFile);
    return;
  }
  if (g_sent < 0) idhost_log(kName, "first level %.3f", v);
  else idhost_log(kName, "level %.3f", v);
  g_sent = v;
  g_pending_count = 0;
}

static void look(void) {
  if (g_looked) return;
  g_looked = true;
  if (idhost_framework(kName, "CoreBrightness")) {
    Class cls = NSClassFromString(@"BrightnessSystemClient");
    if (cls) {
      g_client = [[cls alloc] init];
      if (isnan(from_client()))
        idhost_log(kName, "BrightnessSystemClient: no numeric brightness property yet");
    } else {
      idhost_log(kName, "no BrightnessSystemClient");
    }
  }
  void* bbs = idhost_framework(kName, "BackBoardServices");
  if (bbs) {
    g_get = (GetCurrent)dlsym(bbs, "BKSDisplayBrightnessGetCurrent");
    g_set = (SetCurrent)dlsym(bbs, "BKSDisplayBrightnessSet");
  }
  if (g_get) idhost_log(kName, "BKSDisplayBrightnessGetCurrent %.3f", (double)g_get());
  if (!g_client && !g_get)
    idhost_log(kName, "no brightness source: iOS's brightness stays in iOS");
}

static double level(void) {
  look();
  double core = from_client();
  if (!isnan(core)) return core;
  if (g_get) return g_get();
  return NAN;
}

static void apply_host(float v) {
  look();
  if (v < 0) v = 0;
  if (v > 1) v = 1;
  BOOL property = NO, bks = NO;
  if (g_client && [g_client respondsToSelector:@selector(setProperty:forKey:)]) {
    NSString* key = g_key ? g_key : @"DisplayBrightness";
    if ([(id)g_client setProperty:@(v) forKey:key]) property = YES;
    if (!property && g_key && ![g_key isEqualToString:@"DisplayBrightness"])
      property = [(id)g_client setProperty:@(v) forKey:@"DisplayBrightness"];
  }
  // CoreBrightness' property client can accept the write while backboardd's own brightness
  // still needs the BackBoardServices call (the same one the slider path uses).
  if (g_set) {
    g_set(v, 1);
    bks = YES;
  }
  idhost_log(kName, "host set %.3f property=%d bks=%d", v, property, bks);
}

static time_t g_started;
static struct timespec g_seed_seen;
static off_t g_seed_size = -1;

// Apply Android's brightness seed only after SpringBoard is up (home-ready is rewritten for
// this boot). Calling CoreBrightness/BackBoardServices before backboardd is ready stalls boot.
static void check_seed(void) {
  struct stat ready;
  if (stat("/private/var/idroid/home-ready", &ready) != 0 || ready.st_mtime < g_started) return;
  struct stat st;
  if (stat("/private/var/idroid/brightness.set", &st) != 0) return;
  if (g_seed_size == st.st_size && g_seed_seen.tv_sec == st.st_mtimespec.tv_sec &&
      g_seed_seen.tv_nsec == st.st_mtimespec.tv_nsec)
    return;
  FILE* f = fopen("/private/var/idroid/brightness.set", "r");
  if (!f) return;
  char text[64];
  size_t n = fread(text, 1, sizeof text - 1, f);
  fclose(f);
  text[n] = 0;
  char* end = NULL;
  double v = strtod(text, &end);
  if (end == text || v < 0 || v > 1) return;
  g_seed_seen = st.st_mtimespec;
  g_seed_size = st.st_size;
  apply_host((float)v);
}

static void start(dispatch_queue_t queue) {
  g_started = time(NULL);
  g_seq = (long long)time(NULL) * 1000;
  g_session = g_seq;
  idhost_every(queue, kPeriod, ^{
    publish(level());
  });
  idhost_every(queue, 0.5, ^{
    check_seed();
  });
}

IDHOST_MODULE(brightness, start)
