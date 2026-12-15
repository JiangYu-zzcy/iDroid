// SPDX-License-Identifier: GPL-3.0-or-later

// iOS's Low Power Mode follows Android's battery saver: the app (SystemModes.java) writes kFile
// when it shows and whenever battery saver changes:
//   1 on   or   1 off
// and this module turns Low Power Mode on or off to match, through CoreDuet's _CDBatterySaver,
// what the switch in Settings > Battery and Control Center use. iOS then does less in the
// background, which is this phone's battery too.
//
// A setting that does not take is tried again every kRetry seconds, kTries times. Between
// changes on Android's side, iOS's own switch is left as the user puts it.
#include "hostd.h"

#include <objc/runtime.h>
#include <stdio.h>
#include <string.h>

static const char kName[] = "lowpower";
static const char kFile[] = "lowpower";
static const double kRetry = 2;
static const int kTries = 60;

@interface NSObject (IDroidBatterySaver)
+ (id)batterySaver;
+ (id)sharedInstance;
- (long long)getPowerMode;
- (BOOL)setPowerMode:(long long)mode error:(id*)error;
@end

static NSObject* g_saver;
static bool g_tried;
static int g_want = -1;  // 1 on, 0 off; -1: nothing said yet
static int g_left;
static char g_text[64];  // the app's line being applied (idhost_applied once it holds)

static NSObject* saver(void) {
  if (g_saver || g_tried) return g_saver;
  g_tried = true;
  if (!idhost_framework(kName, "CoreDuet")) return nil;
  Class cls = NSClassFromString(@"_CDBatterySaver");
  if (!cls) {
    idhost_log(kName, "CoreDuet has no _CDBatterySaver");
    return nil;
  }
  if ([cls respondsToSelector:@selector(batterySaver)]) g_saver = [cls batterySaver];
  else if ([cls respondsToSelector:@selector(sharedInstance)]) g_saver = [cls sharedInstance];
  if (!g_saver || ![g_saver respondsToSelector:@selector(setPowerMode:error:)]) {
    idhost_log(kName, "_CDBatterySaver has no instance with setPowerMode:error:");
    g_saver = nil;
  }
  return g_saver;
}

static int current(NSObject* s) {
  if ([s respondsToSelector:@selector(getPowerMode)]) return [s getPowerMode] == 1;
  return [[NSProcessInfo processInfo] isLowPowerModeEnabled];
}

static void settle(void) {
  if (g_want < 0 || g_left <= 0) return;
  NSObject* s = saver();
  if (!s) {
    g_left = 0;
    return;
  }
  int now = current(s);
  if (now == g_want) {
    g_left = 0;
    idhost_applied(kFile, g_text);
    return;
  }
  id error = nil;
  BOOL ok = [s setPowerMode:g_want error:&error];
  int after = current(s);
  idhost_log(kName, "%d -> %d: %s, now %d%s%s", now, g_want, ok ? "accepted" : "refused", after,
             error ? ": " : "", error ? [[error description] UTF8String] : "");
  if (after == g_want) {
    g_left = 0;
    idhost_applied(kFile, g_text);
  }
  else if (--g_left == 0) idhost_log(kName, "iOS keeps %d; giving up until Android changes", after);
}

static void start(dispatch_queue_t queue) {
  idhost_watch(queue, kFile, 1, ^(const char* text) {
    int version = 0;
    char word[8];
    if (sscanf(text, "%d %7s", &version, word) != 2 || version != 1) return;
    int want = !strcmp(word, "on") ? 1 : !strcmp(word, "off") ? 0 : -1;
    if (want < 0) return;
    if (!idhost_is_new(kFile, text)) {
      // Back to the value applied last: a retry still pending for another one is dropped.
      g_want = -1;
      g_left = 0;
      return;
    }
    snprintf(g_text, sizeof g_text, "%s", text);
    g_want = want;
    g_left = kTries;
    settle();
  });
  idhost_every(queue, kRetry, ^{
    settle();
  });
}

IDHOST_MODULE(lowpower, start)
