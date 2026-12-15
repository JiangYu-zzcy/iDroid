// SPDX-License-Identifier: GPL-3.0-or-later

// Android's dark mode, as iOS's appearance. The app (SystemModes.java) writes kFile when it
// shows and whenever Android's night mode changes:
//   1 dark   or   1 light
// and this module sets iOS's Light/Dark setting to match, through UISUserInterfaceStyleMode
// (UIKitServices), the class behind the switch in Settings > Display & Brightness.
//
// A setting that does not take (early in a boot, before what keeps it is up) is tried again
// every kRetry seconds, kTries times. Between changes on Android's side, iOS's own switch is
// left as the user puts it.
#include "hostd.h"

#include <objc/runtime.h>

#include <stdio.h>
#include <string.h>

static const char kName[] = "appearance";
static const char kFile[] = "appearance";
static const double kRetry = 2;
static const int kTries = 60;

// UIKitServices' private interface, looked up when used: a firmware that lacks any of it is
// said in the log, not a crash.
@interface NSObject (IDroidStyleMode)
- (instancetype)initWithDelegate:(id)delegate;
- (long long)modeValue;
- (void)setModeValue:(long long)value;
@end

enum { kModeLight = 1, kModeDark = 2 };

static NSObject* g_mode;
static bool g_tried;
static long long g_want;  // what Android said last (0: nothing yet)
static int g_left;        // tries left at setting it
static char g_text[64];   // the app's line being applied (idhost_applied once it holds)

static NSObject* style_mode(void) {
  if (g_mode || g_tried) return g_mode;
  g_tried = true;
  if (!idhost_framework(kName, "UIKitServices")) return nil;
  Class cls = NSClassFromString(@"UISUserInterfaceStyleMode");
  if (!cls) {
    idhost_log(kName, "UIKitServices has no UISUserInterfaceStyleMode");
    return nil;
  }
  SEL needed[] = {@selector(initWithDelegate:), @selector(modeValue), @selector(setModeValue:)};
  for (size_t i = 0; i < sizeof needed / sizeof *needed; ++i) {
    if (![cls instancesRespondToSelector:needed[i]]) {
      idhost_log(kName, "UISUserInterfaceStyleMode has no %s", sel_getName(needed[i]));
      return nil;
    }
  }
  g_mode = [[cls alloc] initWithDelegate:nil];
  return g_mode;
}

static void settle(void) {
  if (!g_want || g_left <= 0) return;
  NSObject* mode = style_mode();
  if (!mode) {
    g_left = 0;
    return;
  }
  long long now = [mode modeValue];
  if (now == g_want) {
    g_left = 0;
    idhost_applied(kFile, g_text);
    return;
  }
  [mode setModeValue:g_want];
  long long after = [mode modeValue];
  idhost_log(kName, "%lld -> %lld: now %lld", now, g_want, after);
  if (after == g_want) {
    g_left = 0;
    idhost_applied(kFile, g_text);
  }
  else if (--g_left == 0) idhost_log(kName, "iOS keeps %lld; giving up until Android changes", after);
}

static void start(dispatch_queue_t queue) {
  idhost_watch(queue, kFile, 1, ^(const char* text) {
    int version = 0;
    char style[16];
    if (sscanf(text, "%d %15s", &version, style) != 2 || version != 1) {
      idhost_log(kName, "cannot read \"%s\"", text);
      return;
    }
    long long want = !strcmp(style, "dark") ? kModeDark : !strcmp(style, "light") ? kModeLight : 0;
    if (!want) return;
    if (!idhost_is_new(kFile, text)) {
      // Back to the value applied last: a retry still pending for another one is dropped.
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

IDHOST_MODULE(appearance, start)
