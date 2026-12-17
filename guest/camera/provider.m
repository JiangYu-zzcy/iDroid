// SPDX-License-Identifier: GPL-3.0-or-later
// Private class layouts, stream properties and callback signatures were
// observed at the provider boundary on the iPhone14,7 guest.
#include <Accelerate/Accelerate.h>
#include <CoreFoundation/CoreFoundation.h>
#include <CoreMedia/CMFormatDescription.h>
#include <CoreMedia/CMSync.h>
#include <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <objc/runtime.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include "camperf.h"

// Flow control between the capture pump and the preview-layer hook (same camera daemon):
// the pump counts preview frames it emitted, the preview layer counts samples it drained.
// At most two frames are allowed in the camera graph so latency stays at the pipeline's
// own depth instead of growing into a multi-second queue.
volatile long long idroidPreviewProduced = 0;
volatile long long idroidPreviewConsumed = 0;

// CMCapture graph construction on an iPhone without Apple's Neural Engine. A few
// nodes (SmartStyle, TextureStyle, the responsive-shutter raw ring) are created from
// capabilities that default to on for this profile; their initializers fail here and
// BWGraph then throws "Can't add a nil node" while adding the node. Answer those
// getters as disabled, and log graph additions while the camera diagnostics flag is on.
static int idroid_camera_debug(void) {
  return access("/private/var/mobile/Media/iDroidCameraPerf", F_OK) == 0;
}
static long idroid_return_zero(id self, SEL cmd) {
  (void)self;
  (void)cmd;
  return 0;
}
static void idroid_hook_getter(const char *clsname, const char *selname) {
  Class c = objc_getClass(clsname);
  if (!c) {
    if (idroid_camera_debug()) fprintf(stderr, "idroid-camera hook: class %s missing\n", clsname);
    return;
  }
  Method m = class_getInstanceMethod(c, sel_registerName(selname));
  if (!m) {
    if (idroid_camera_debug()) fprintf(stderr, "idroid-camera hook: %s %s missing\n", clsname, selname);
    return;
  }
  method_setImplementation(m, (IMP)idroid_return_zero);
  if (idroid_camera_debug()) fprintf(stderr, "idroid-camera hook: %s %s -> 0\n", clsname, selname);
}
static BOOL (*idroid_graph_add_error)(id, SEL, id, void **);
static BOOL idroid_graph_add_error_hook(id self, SEL cmd, id node, void **error) {
  if (idroid_camera_debug())
    fprintf(stderr, "idroid-graph addNode: %s caller=%p\n",
            node ? object_getClassName(node) : "(nil)", __builtin_return_address(0));
  return idroid_graph_add_error(self, cmd, node, error);
}
static void idroid_install_camera_hooks(void) {
  static int done = 0;
  if (done) return;
  done = 1;
  static const struct { const char *cls; const char *sel; } getters[] = {
      {"FigCaptureSourceCommonSettings", "smartStyleRenderingVersion"},
      {"FigCaptureSourceCommonSettings", "textureStyleRenderingVersion"},
      {"FigCaptureSourceVideoFormat", "isSmartStyleRenderingSupported"},
      {"FigCaptureSourceVideoFormat", "isTextureStyleSupported"},
      {"FigCaptureSessionConfiguration", "smartStyleRenderingEnabled"},
      {"FigCaptureSessionConfiguration", "smartStyleReversibilityEnabled"},
      {"FigCaptureSessionConfiguration", "textureStyleEnabled"},
      {"FigCaptureSessionParsedConfiguration", "smartStyleRenderingEnabled"},
      {"FigCaptureSessionParsedConfiguration", "smartStyleReversibilityEnabled"},
      {"FigCaptureSessionParsedConfiguration", "textureStyleEnabled"},
      {"FigCapturePhotonicEngineSinkPipelineConfiguration", "responsiveShutterSupported"},
      {"FigCaptureStillImageUnifiedBracketingSinkPipelineConfiguration", "responsiveShutterSupported"},
  };
  for (size_t i = 0; i < sizeof(getters) / sizeof(getters[0]); i++)
    idroid_hook_getter(getters[i].cls, getters[i].sel);
  Class graph = objc_getClass("BWGraph");
  if (!graph) {
    done = 0;
    return;
  }
  Method addError = class_getInstanceMethod(graph, sel_registerName("addNode:error:"));
  if (addError && !idroid_graph_add_error) {
    idroid_graph_add_error = (void *)method_getImplementation(addError);
    method_setImplementation(addError, (IMP)idroid_graph_add_error_hook);
  }
}
__attribute__((constructor)) static void idroid_provider_ctor(void) {
  idroid_install_camera_hooks();
}

#define TORCH_DEVICE "/dev/idroid-torch"
#define TORCH_REQUEST_MAGIC 0x52544449u /* 'IDTR' */
#define TORCH_STATUS_MAGIC 0x53544449u  /* 'IDTS' */
#define TORCH_REQUEST_OFF 0u
#define TORCH_REQUEST_ON 1u
#define TORCH_FLAG_AVAILABLE (1u << 0)
#define TORCH_FLAG_ON (1u << 1)
#define TORCH_FLAG_HAS_FLASH (1u << 2)
#define TORCH_FLAG_KNOWN (1u << 3)
#define TORCH_FLAG_BRIDGE_ENABLED (1u << 4)

struct __attribute__((packed)) TorchRequest {
  uint32_t magic;
  uint32_t on;
  float level;
};

struct __attribute__((packed)) TorchStatus {
  uint32_t magic;
  uint32_t flags;
  uint32_t max_strength;
  float level;
};
extern int CMDerivedObjectCreate(CFAllocatorRef, const void *, const void *,
                                 CFTypeRef *);
extern const void *FigCaptureDeviceGetClassID(void),
    *FigCaptureStreamGetClassID(void);
extern void *CMBaseObjectGetDerivedStorage(CFTypeRef);

typedef int (*CopyProperty)(CFTypeRef, CFStringRef, CFAllocatorRef,
                            CFTypeRef *);
typedef int (*SetProperty)(CFTypeRef, CFStringRef, CFTypeRef);
struct Base {
  uintptr_t version;
  size_t storage;
  void *equal;
  int (*invalidate)(CFTypeRef);
  void (*finalize)(CFTypeRef);
  void *description;
  CopyProperty copy;
  SetProperty set;
  void *barrier, *protocols;
};
struct Table {
  const void *reserved;
  const struct Base *base;
  const void *methods;
};
struct StreamState {
  pthread_mutex_t lock;
  pthread_cond_t done;
  bool lockInit;
  NSMutableDictionary *properties;
  NSArray *videoOutputs; /* advertised FigCaptureStream output names (immutable) */
  bool hasStillOutput;
  int width, height;
  /* The preview outputs' buffer size: the sensor's aspect, no larger than 1080p. The full
     sensor size stays for StillImage, so preview frames are not upscaled into a 12 MP
     buffer and converted per frame (the rear camera's preview cost). */
  int previewWidth, previewHeight;
  bool front;
  /* The kernel device the stream opens (its byte to the app: 5 back, 6 ultra wide, 7 front),
     the Fig port type and the profile's uniqueName (fwprep's iDroidStream, iDroidPortType). */
  const char *device;
  CFStringRef port;
  CFStringRef unique;
  int control; /* fd + 1 while active, zero-initialized by Core Media */
  int torchFd; /* /dev/idroid-torch fd + 1 while active */
  float torchLevel;
  bool torchConfirmedOn;
  uint64_t torchOnDeadlineNs;
  bool torchStatusValid;
  struct TorchStatus torchStatus;
  uint64_t torchGen;
  uint64_t session;
  bool pumping;
  pthread_t pumpThread;
  bool hasPumpThread;
};

#define IDROID_PIXEL_FORMAT_DEPTH16 0x68646570u /* 'hdep' */
#define IDROID_PIXEL_FORMAT_DEPTH32 0x66333264u /* 'f32d' */

enum {
  CAMERA_OUTPUT_PREVIEW = 0,
  CAMERA_OUTPUT_STILL = 1,
  CAMERA_OUTPUT_MOVIE = 2,
  CAMERA_OUTPUT_DEPTH = 3,
};

static bool output_is_depth(NSString *name) {
  if (![name isKindOfClass:[NSString class]]) return false;
  NSString *lower = [name lowercaseString];
  return [lower containsString:@"depth"] || [lower containsString:@"pointcloud"] ||
         [lower containsString:@"disparity"];
}

// Largest even size with the sensor's aspect ratio whose short side is at most 1080 and long
// side at most 1920: 1440x1080 for a 4:3 12 MP rear camera.
static void preview_dimensions(int w, int h, int *pw, int *ph) {
  if (w <= 0 || h <= 0) { *pw = 1280; *ph = 720; return; }
  double scale = 1.0;
  int longSide = w > h ? w : h, shortSide = w > h ? h : w;
  if (shortSide > 1080) scale = 1080.0 / shortSide;
  if (longSide * scale > 1920) scale = 1920.0 / longSide;
  int rw = (int)(w * scale + 0.5) & ~1;
  int rh = (int)(h * scale + 0.5) & ~1;
  if (rw < 2) rw = 2;
  if (rh < 2) rh = 2;
  *pw = rw;
  *ph = rh;
}

static int output_kind(NSString *name) {
  if ([name isEqualToString:@"StillImage"]) return CAMERA_OUTPUT_STILL;
  if ([name caseInsensitiveCompare:@"Movie"] == NSOrderedSame) return CAMERA_OUTPUT_MOVIE;
  if (output_is_depth(name)) return CAMERA_OUTPUT_DEPTH;
  return CAMERA_OUTPUT_PREVIEW;
}

static uint64_t torch_now_ns(void) {
  struct timespec ts;
  if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
  return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static bool torch_read_status(int fd, struct TorchStatus *out) {
  bool got = false;
  for (;;) {
    struct TorchStatus st;
    ssize_t n;
    do {
      n = read(fd, &st, sizeof(st));
    } while (n < 0 && errno == EINTR);
    if (n != (ssize_t)sizeof(st)) break;
    if (st.magic == TORCH_STATUS_MAGIC) {
      if (out) *out = st;
      got = true;
    }
  }
  return got;
}

static void torch_reconcile_status_locked(struct StreamState *state,
                                          const struct TorchStatus *st,
                                          uint64_t now) {
  state->torchStatus = *st;
  state->torchStatusValid = true;
  const bool usable = (st->flags & TORCH_FLAG_HAS_FLASH) &&
                      (st->flags & TORCH_FLAG_AVAILABLE);
  if (!usable) {
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
    return;
  }
  if (st->flags & TORCH_FLAG_ON) {
    if (state->torchLevel > 0.0f) state->torchConfirmedOn = true;
    return;
  }
  if (state->torchLevel > 0.0f &&
      (state->torchConfirmedOn || now >= state->torchOnDeadlineNs)) {
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
  }
}

static void torch_drain_locked(struct StreamState *state, int fd) {
  const uint64_t now = torch_now_ns();
  for (;;) {
    struct TorchStatus st;
    ssize_t n;
    do {
      n = read(fd, &st, sizeof(st));
    } while (n < 0 && errno == EINTR);
    if (n == 0) {
      state->torchLevel = 0.0f;
      state->torchConfirmedOn = false;
      state->torchOnDeadlineNs = 0;
      break;
    }
    if (n != (ssize_t)sizeof(st)) break;
    if (st.magic == TORCH_STATUS_MAGIC)
      torch_reconcile_status_locked(state, &st, now);
  }
  if (state->torchLevel > 0.0f && !state->torchConfirmedOn &&
      state->torchStatusValid && !(state->torchStatus.flags & TORCH_FLAG_ON) &&
      now >= state->torchOnDeadlineNs) {
    state->torchLevel = 0.0f;
    state->torchOnDeadlineNs = 0;
  }
}

static bool torch_status_supports_flash(const struct TorchStatus *st) {
  // Once the host has reported hardware capability, follow TORCH_FLAG_HAS_FLASH.
  // Before the first Android report arrives, advertise TorchLevel only when the
  // host torch listener (--torch-socket) is actually active; suppress it when disabled.
  if (st->flags & TORCH_FLAG_KNOWN)
    return (st->flags & TORCH_FLAG_HAS_FLASH) != 0;
  return (st->flags & TORCH_FLAG_BRIDGE_ENABLED) != 0;
}

static bool torch_host_has_flash(struct StreamState *state) {
  if (state->front || !state->lockInit) return false;
  pthread_mutex_lock(&state->lock);
  if (state->torchFd) {
    torch_drain_locked(state, state->torchFd - 1);
    if (state->torchStatusValid) {
      bool has = torch_status_supports_flash(&state->torchStatus);
      pthread_mutex_unlock(&state->lock);
      return has;
    }
  }
  pthread_mutex_unlock(&state->lock);

  int fd = open(TORCH_DEVICE, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) return false;
  struct pollfd pfd = {fd, POLLIN, 0};
  int pr;
  do {
    pr = poll(&pfd, 1, 20);
  } while (pr < 0 && errno == EINTR);
  struct TorchStatus st;
  bool ok = torch_read_status(fd, &st);
  close(fd);
  return ok && torch_status_supports_flash(&st);
}

static bool torch_send_request(int fd, uint32_t on, float level) {
  struct TorchRequest req = {TORCH_REQUEST_MAGIC, on, level};
  ssize_t n;
  do {
    n = send(fd, &req, sizeof(req), MSG_DONTWAIT);
  } while (n < 0 && errno == EINTR);
  return n == (ssize_t)sizeof(req);
}

static int torch_set_level(struct StreamState *state, CFTypeRef v) {
  if (state->front) return -12784;
  if (!state->lockInit) return -12780;
  if (!v || ![(id)v isKindOfClass:[NSNumber class]]) return -12780;
  float level = [(NSNumber *)v floatValue];
  if (isnan(level) || isinf(level) || level < 0.0f || level > 1.0f) return -12780;

  if (level <= 0.0f) {
    int fd = -1;
    pthread_mutex_lock(&state->lock);
    state->torchGen++;
    if (state->torchFd) {
      fd = state->torchFd - 1;
      torch_drain_locked(state, fd);
      (void)torch_send_request(fd, TORCH_REQUEST_OFF, 0.0f);
      state->torchFd = 0;
    }
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
    state->torchStatusValid = false;
    pthread_mutex_unlock(&state->lock);
    if (fd >= 0) {
      close(fd);
      return 0;
    }
    return torch_host_has_flash(state) ? 0 : -12784;
  }

  pthread_mutex_lock(&state->lock);
  int fd = state->torchFd ? state->torchFd - 1 : -1;
  uint64_t gen = state->torchGen;
  int closeFd = -1;
  if (fd < 0) {
    pthread_mutex_unlock(&state->lock);
    int openedFd = open(TORCH_DEVICE, O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (openedFd < 0) return -12780;
    struct pollfd pfd = {openedFd, POLLIN, 0};
    int pr;
    do {
      pr = poll(&pfd, 1, 20);
    } while (pr < 0 && errno == EINTR);
    struct TorchStatus openedStatus;
    bool openedStatusValid = torch_read_status(openedFd, &openedStatus);

    pthread_mutex_lock(&state->lock);
    if (state->torchGen != gen) {
      // A concurrent OFF or stream stop superseded this ON while opening.
      pthread_mutex_unlock(&state->lock);
      close(openedFd);
      return -12780;
    }
    if (state->torchFd) {
      fd = state->torchFd - 1;
      closeFd = openedFd;
    } else {
      fd = openedFd;
      state->torchFd = fd + 1;
      state->torchStatusValid = openedStatusValid;
      if (openedStatusValid) state->torchStatus = openedStatus;
    }
  }

  torch_drain_locked(state, fd);
  if (state->torchStatusValid &&
      (!(state->torchStatus.flags & TORCH_FLAG_HAS_FLASH) ||
       !(state->torchStatus.flags & TORCH_FLAG_AVAILABLE))) {
    int err = torch_status_supports_flash(&state->torchStatus) ? -12780 : -12784;
    state->torchFd = 0;
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
    state->torchStatusValid = false;
    pthread_mutex_unlock(&state->lock);
    close(fd);
    if (closeFd >= 0) close(closeFd);
    return err;
  }
  bool ok = torch_send_request(fd, TORCH_REQUEST_ON, level);
  if (!ok) {
    state->torchFd = 0;
    state->torchLevel = 0.0f;
    state->torchConfirmedOn = false;
    state->torchOnDeadlineNs = 0;
    state->torchStatusValid = false;
    pthread_mutex_unlock(&state->lock);
    close(fd);
    if (closeFd >= 0) close(closeFd);
    return -12780;
  }
  state->torchLevel = level;
  state->torchConfirmedOn =
      state->torchStatusValid && (state->torchStatus.flags & TORCH_FLAG_ON) != 0;
  state->torchOnDeadlineNs = torch_now_ns() + 500000000ULL;
  pthread_mutex_unlock(&state->lock);
  if (closeFd >= 0) close(closeFd);
  return 0;
}

static int stream_copy(CFTypeRef o, CFStringRef k, CFAllocatorRef a,
                       CFTypeRef *out) {
  (void)a;
  *out = NULL;
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  enum { minFrameRate = 15, maxFrameRate = 30 };
  NSDictionary *empty = [NSDictionary dictionary];
  NSDictionary *previewConfiguration =
      @{@"Width" : @(state->previewWidth),
        @"Height" : @(state->previewHeight),
        @"PixelFormat" : @0x34323066};
  NSDictionary *stillConfiguration =
      @{@"Width" : @(state->width),
        @"Height" : @(state->height),
        @"PixelFormat" : @0x34323066};
  NSDictionary *depthConfiguration =
      @{@"Width" : @(state->previewWidth),
        @"Height" : @(state->previewHeight),
        @"PixelFormat" : @(IDROID_PIXEL_FORMAT_DEPTH16)};
  NSMutableDictionary *colorInfo = [NSMutableDictionary dictionary];
  NSMutableDictionary *configurations = [NSMutableDictionary dictionary];
  for (NSString *name in state->videoOutputs) {
    colorInfo[name] = empty;
    if (output_is_depth(name))
      configurations[name] = depthConfiguration;
    else if ([name isEqualToString:@"StillImage"])
      configurations[name] = stillConfiguration;
    else
      configurations[name] = previewConfiguration;
  }
  NSDictionary *values = @{
    @"VideoOutputsColorInfo" : colorInfo,
    @"MultipleOutputSupportEnabled" : @YES,
    @"VideoOutputConfigurations" : configurations,
    @"VideoOutputHandlers" : [NSDictionary dictionary],
    @"VideoOutputsEnabled" : [NSDictionary dictionary],
    @"MinimumFrameRate" : @(minFrameRate),
    @"MaximumFrameRate" : @(maxFrameRate),

    @"SupportedColorSpaces" : @[ @0 ],
    @"FormatIndex" : @0,
    @"PortType" : (NSString *)state->port,
    @"UniqueID" : (NSString *)state->unique
  };
  if (CFEqual(k, CFSTR("TorchLevel"))) {
    if (!torch_host_has_flash(state)) return -12784;
    pthread_mutex_lock(&state->lock);
    if (state->torchFd) torch_drain_locked(state, state->torchFd - 1);
    float level = state->torchLevel;
    pthread_mutex_unlock(&state->lock);
    *out = CFRetain((CFTypeRef) @(level));
    return 0;
  }
  pthread_mutex_lock(&state->lock);
  id v = state->properties[(NSString *)k];
  if (v) {
    *out = CFRetain((CFTypeRef)v);
    pthread_mutex_unlock(&state->lock);
    return 0;
  }
  if (CFEqual(k, CFSTR("SupportedPropertiesDictionary"))) {
    NSMutableDictionary *props = [NSMutableDictionary dictionary];
    for (NSString *name in values)
      props[name] = [NSDictionary dictionary];
    // Expose everything the prepared profile puts in iDroidLensProperties (the lens
    // numbers plus sensor/module properties the capture pipeline reads).
    for (NSString *name in state->properties)
      if ([name isKindOfClass:[NSString class]]) props[name] = empty;
    pthread_mutex_unlock(&state->lock);
    if (torch_host_has_flash(state))
      props[@"TorchLevel"] = [NSDictionary dictionary];
    props[@"StillImageCaptureNow"] = [NSDictionary dictionary];
    props[@"SupportedFormatsArray"] = [NSDictionary dictionary];
    *out = CFRetain((CFTypeRef)props);
    return 0;
  }
  pthread_mutex_unlock(&state->lock);
  v = values[(NSString *)k];
  if (v) {
    *out = CFRetain((CFTypeRef)v);
    return 0;
  }
  if (CFEqual(k, CFSTR("SupportedFormatsArray"))) {
    CMFormatDescriptionRef fmt = NULL;
    CMVideoFormatDescriptionCreate(NULL, 0x34323066, state->width, state->height, NULL, &fmt);
    NSDictionary *previewOutput = @{
      @"NativeWidth" : @(state->previewWidth),
      @"NativeHeight" : @(state->previewHeight),
      @"SupportedPixelFormats" : @[ @0x34323076, @0x34323066 ]
    };
    NSDictionary *stillOutput = @{
      @"NativeWidth" : @(state->width),
      @"NativeHeight" : @(state->height),
      @"SupportedPixelFormats" : @[ @0x34323076, @0x34323066 ]
    };
    NSDictionary *depthOutput = @{
      @"NativeWidth" : @(state->previewWidth),
      @"NativeHeight" : @(state->previewHeight),
      @"SupportedPixelFormats" :
          @[ @(IDROID_PIXEL_FORMAT_DEPTH16), @(IDROID_PIXEL_FORMAT_DEPTH32) ]
    };
    NSMutableDictionary *supportedOutputs = [NSMutableDictionary dictionary];
    for (NSString *name in state->videoOutputs) {
      if (output_is_depth(name))
        supportedOutputs[name] = depthOutput;
      else if ([name isEqualToString:@"StillImage"])
        supportedOutputs[name] = stillOutput;
      else
        supportedOutputs[name] = previewOutput;
    }
    if (fmt) {
      *out = CFRetain((CFTypeRef) @[ @{
        @"SupportedOutputs" : supportedOutputs,
        @"SensorWidth" : @(state->width),
        @"SensorHeight" : @(state->height),
        @"FormatDescription" : (id)fmt,
        @"VideoMaxFrameRate" : @(maxFrameRate),
        @"VideoMinFrameRate" : @(minFrameRate),
        // Without this, AVCaptureDeviceFormat.maxExposureDuration is zero.
        // Round up to whole microseconds; Fig caps it at exactly 1/minFrameRate.
        @"VideoMaxIntegrationTime" : @((1000000 + minFrameRate - 1) / minFrameRate)
      } ]);
      CFRelease(fmt);
    }
  }
  return *out ? 0 : -12784;
}
static int set(CFTypeRef o, CFStringRef k, CFTypeRef v) {
  if (CFEqual(k, CFSTR("FormatIndex")))
    return [(NSNumber *)v intValue] == 0 ? 0 : -12784;
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  if (CFEqual(k, CFSTR("TorchLevel")))
    return torch_set_level(state, v);
  if (CFEqual(k, CFSTR("StillImageCaptureNow"))) {
    int err = -12780;
    pthread_mutex_lock(&state->lock);
    if (state->control && state->hasStillOutput) {
      const uint8_t shutter = 1;
      ssize_t n;
      do {
        n = send(state->control - 1, &shutter, 1, MSG_DONTWAIT);
      } while (n < 0 && errno == EINTR);
      if (n == 1) err = 0;
    }
    pthread_mutex_unlock(&state->lock);
    return err;
  }
  id old = nil;
  pthread_mutex_lock(&state->lock);
  if (!state->properties)
    state->properties = [[NSMutableDictionary alloc] init];
  old = [state->properties[(NSString *)k] retain];
  if (v)
    state->properties[(NSString *)k] = (id)v;
  else
    [state->properties removeObjectForKey:(NSString *)k];
  pthread_mutex_unlock(&state->lock);
  [old release];
  return 0;
}
typedef void (^FrameHandler)(CVPixelBufferRef, CMTime);
static int stop_stream(CFTypeRef stream) {
  struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
  if (!state->lockInit) return 0;
  pthread_mutex_lock(&state->lock);
  state->session++;
  state->torchGen++;
  int fd = state->control ? state->control - 1 : -1;
  state->control = 0;
  // Close the torch descriptor without sending an explicit OFF so ikernel emits
  // ownership-aware RELEASE (preserving a flashlight turned back on from Android).
  int tfd = state->torchFd ? state->torchFd - 1 : -1;
  state->torchFd = 0;
  state->torchLevel = 0.0f;
  state->torchConfirmedOn = false;
  state->torchOnDeadlineNs = 0;
  state->torchStatusValid = false;
  state->hasStillOutput = false;
  pthread_mutex_unlock(&state->lock);
  if (tfd >= 0) close(tfd);
  if (fd >= 0) {
    shutdown(fd, SHUT_RDWR);
    close(fd);
  }
  pthread_mutex_lock(&state->lock);
  while (state->pumping &&
         !(state->hasPumpThread && pthread_equal(pthread_self(), state->pumpThread))) {
    pthread_cond_wait(&state->done, &state->lock);
  }
  pthread_mutex_unlock(&state->lock);
  return 0;
}
static bool fill_nv12(CVPixelBufferRef pixel, uint8_t *bytes, size_t width,
                      size_t height) {
  if (CVPixelBufferGetPlaneCount(pixel) != 2 || CVPixelBufferLockBaseAddress(pixel, 0))
    return false;
  const size_t dstWidth = CVPixelBufferGetWidthOfPlane(pixel, 0);
  const size_t dstHeight = CVPixelBufferGetHeightOfPlane(pixel, 0);
  size_t cropWidth = width, cropHeight = height;
  if (width * dstHeight > height * dstWidth)
    cropWidth = (height * dstWidth / dstHeight) & ~(size_t)1;
  else if (width * dstHeight < height * dstWidth)
    cropHeight = (width * dstHeight / dstWidth) & ~(size_t)1;
  // NV12 shares one CbCr pair among four luma samples. Use the same even origin for both planes.
  const size_t left = ((width - cropWidth) / 2) & ~(size_t)1;
  const size_t top = ((height - cropHeight) / 2) & ~(size_t)1;
  vImage_Error err = kvImageNoError;
  for (size_t p = 0; p < 2 && !err; ++p) {
    size_t subsample = p ? 2 : 1;
    uint8_t *plane = p ? bytes + width * height : bytes;
    uint8_t *start = plane + (top / subsample) * width + left;
    vImage_Buffer src = {start, cropHeight / subsample, cropWidth / subsample, width};
    vImage_Buffer dst = {CVPixelBufferGetBaseAddressOfPlane(pixel, p),
                         CVPixelBufferGetHeightOfPlane(pixel, p),
                         CVPixelBufferGetWidthOfPlane(pixel, p),
                         CVPixelBufferGetBytesPerRowOfPlane(pixel, p)};
    if (src.width == dst.width && src.height == dst.height) {
      for (size_t y = 0; y < src.height; ++y)
        memcpy((uint8_t *)dst.data + y * dst.rowBytes, start + y * width, cropWidth);
    } else {
      err = p ? vImageScale_CbCr8(&src, &dst, NULL, kvImageNoFlags)
              : vImageScale_Planar8(&src, &dst, NULL, kvImageNoFlags);
    }
  }
  CVPixelBufferUnlockBaseAddress(pixel, 0);
  return err == kvImageNoError;
}
// Synthetic depth output for ARKit/Measure: a constant 2 m depth plane in the output
// pool's depth format until a Camera2 depth source exists. Handles DepthFloat16 ('hdep')
// and DepthFloat32 ('f32d'); any other format is treated as 'hdep'.
static bool fill_depth(CVPixelBufferRef pixel, uint32_t format) {
  if (CVPixelBufferGetPlaneCount(pixel) != 0 || CVPixelBufferLockBaseAddress(pixel, 0))
    return false;
  uint8_t *base = CVPixelBufferGetBaseAddress(pixel);
  const size_t width = CVPixelBufferGetWidth(pixel);
  const size_t height = CVPixelBufferGetHeight(pixel);
  const size_t stride = CVPixelBufferGetBytesPerRow(pixel);
  bool ok = base != NULL;
  for (size_t y = 0; ok && y < height; ++y) {
    uint8_t *row = base + y * stride;
    if (format == IDROID_PIXEL_FORMAT_DEPTH32) {
      float *values = (float *)row;
      for (size_t x = 0; x < width; ++x) values[x] = 2.0f;
    } else {
      uint16_t *values = (uint16_t *)row;
      const uint16_t two = 0x4000; /* IEEE half 2.0 */
      for (size_t x = 0; x < width; ++x) values[x] = two;
    }
  }
  CVPixelBufferUnlockBaseAddress(pixel, 0);
  return ok;
}
static bool read_all(int fd, void *out, size_t length) {
  uint8_t *p = out;
  while (length) {
    ssize_t n = read(fd, p, length);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return false;
    p += n;
    length -= n;
  }
  return true;
}

struct FrameSize { uint32_t width, height; };

static bool supported_size(struct FrameSize size) {
  return size.width >= 2 && size.height >= 2 && !((size.width | size.height) & 1) &&
         (uint64_t)size.width * size.height <= 4096 * 3072;
}

static void pump(CFTypeRef stream, int fd, uint64_t session, NSArray *outputs, CFStringRef port) {
  struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
  uint8_t *buf = NULL;
  size_t capacity = 0;
  int count = 0;
  bool active;
  pthread_mutex_lock(&state->lock);
  state->pumpThread = pthread_self();
  state->hasPumpThread = true;
  active = (state->session == session && state->control != 0);
  pthread_mutex_unlock(&state->lock);

  struct FrameSize sizes[2];
  NSDictionary *pendingMetadata = nil;
  bool movieFromWire = false;
  int perfFrames = 0;
  int perfDropped = 0;
  if (active && read_all(fd, sizes, sizeof(sizes)) &&
      supported_size(sizes[0]) && supported_size(sizes[1])) {
    camperf("P start sizes=%ux%u,%ux%u mono=%lld", sizes[0].width, sizes[0].height,
            sizes[1].width, sizes[1].height, camperf_ns());
    capacity = 8 + MAX((size_t)sizes[0].width * sizes[0].height,
                       (size_t)sizes[1].width * sizes[1].height) * 3 / 2;
    buf = malloc(capacity);
    static int64_t clockOffsetNs = 0;
    static bool clockOffsetSet = false;
    while (buf) {
      uint8_t tag = 0;
      long long t_tag0 = camperf_ns();
      if (!read_all(fd, &tag, 1)) break;
      long long t_tag1 = camperf_ns();
      if (tag == 3) {
        // Metadata record: int64 timestamp, uint32 length, UTF-8 JSON dictionary.
        uint8_t header[12];
        if (!read_all(fd, header, sizeof(header))) break;
        uint32_t length;
        memcpy(&length, header + 8, sizeof(length));
        if (length > (1u << 20)) break;
        uint8_t *data = length ? malloc(length) : NULL;
        if (length && (!data || !read_all(fd, data, length))) {
          free(data);
          break;
        }
        @autoreleasepool {
          if (data) {
            NSData *json = [NSData dataWithBytesNoCopy:data length:length freeWhenDone:YES];
            id dictionary = [NSJSONSerialization JSONObjectWithData:json options:0 error:NULL];
            if ([dictionary isKindOfClass:[NSDictionary class]]) {
              [pendingMetadata release];
              pendingMetadata = [(NSDictionary *)dictionary retain];
            }
          }
        }
        continue;
      }
      if (tag > 2) break;
      struct FrameSize size;
      bool still = false;
      if (tag == 2) {
        // Paired movie frame: uint16 width, uint16 height, then timestamp + NV12.
        uint8_t wh[4];
        if (!read_all(fd, wh, sizeof(wh))) break;
        uint16_t width, height;
        memcpy(&width, wh, sizeof(width));
        memcpy(&height, wh + 2, sizeof(height));
        size.width = width;
        size.height = height;
        if (!supported_size(size)) break;
        movieFromWire = true;
      } else {
        size = sizes[tag];
        still = tag == 1;
      }
      size_t payload = (size_t)size.width * size.height * 3 / 2;
      if (sizeof(int64_t) + payload > capacity) {
        uint8_t *grown = realloc(buf, sizeof(int64_t) + payload);
        if (!grown) break;
        buf = grown;
        capacity = sizeof(int64_t) + payload;
      }
      if (!read_all(fd, buf, sizeof(int64_t) + payload)) break;
      long long t_got = camperf_ns();
      pthread_mutex_lock(&state->lock);
      active = (state->session == session && state->control != 0);
      pthread_mutex_unlock(&state->lock);
      if (!active) break;
      int64_t timestamp;
      memcpy(&timestamp, buf, sizeof(timestamp));
      // Map the Android sensor timestamp into the guest CLOCK_MONOTONIC domain. The smallest
      // observed (receive - sensor) offset is the clock-domain offset plus the minimum
      // pipeline delay; anchoring the first frame's receive time instead would add that
      // frame's startup delay (hundreds of ms) to every later pts.
      int64_t clockOff = (int64_t)t_got - timestamp;
      if (!clockOffsetSet || clockOff < clockOffsetNs) {
        clockOffsetNs = clockOff;
        clockOffsetSet = true;
      }
      int64_t captureMono = timestamp + clockOffsetNs;
      CMTime pts = CMTimeMake(captureMono, 1000000000);
      long long perfNowCm = CMClockGetTime(CMClockGetHostTimeClock()).value;
      @autoreleasepool {
        NSMutableDictionary *metadata = [NSMutableDictionary dictionary];
        metadata[@"PortType"] = (NSString *)port;
        // FigCaptureMetadataUtilities and the Live Photo JPEG compressor read these
        // from every sample buffer; without them the still metadata conversion and
        // BWIrisStagingNode's intermediate JPEG both fail.
        // BWExposureAnalyticsMonitor, FigMotionProcessingUtilities and FigIrisAutoTrimmer
        // read these from every sample buffer. A zero-sample FigISPMotionData (8-byte
        // header, sampleCount at offset 4) satisfies the motion walkers and lets Live
        // Photo trimming record the movie instead of dropping it.
        static const uint8_t noMotion[8] = {0};
        metadata[@"StillImageProcessingFlags"] = @0;
        metadata[@"StillImageSceneFlags"] = @0;
        metadata[@"ISPMotionData"] = [NSData dataWithBytes:noMotion length:sizeof(noMotion)];
        metadata[@"ISPMotionDataGroupDelay"] = @0;
        metadata[@"FNumber"] = @1.6;
        metadata[@"LensFNumber"] = @1.6;
        metadata[@"FocalLength"] = @5.84;
        if (pendingMetadata) [metadata addEntriesFromDictionary:pendingMetadata];
        for (NSDictionary *output in outputs) {
          int kind = [output[@"Kind"] intValue];
          if (kind == CAMERA_OUTPUT_PREVIEW && !still && tag == 0) {
            long long prod = __atomic_load_n(&idroidPreviewProduced, __ATOMIC_RELAXED);
            long long cons = __atomic_load_n(&idroidPreviewConsumed, __ATOMIC_RELAXED);
            if (cons > 0 && prod - cons >= 1) {
              ++perfDropped;
              continue;
            }
          }
          bool takes;
          if (still) {
            takes = kind == CAMERA_OUTPUT_STILL;
          } else if (tag == 2) {
            takes = kind == CAMERA_OUTPUT_MOVIE;
          } else if (kind == CAMERA_OUTPUT_MOVIE) {
            takes = !movieFromWire;
          } else {
            takes = kind == CAMERA_OUTPUT_PREVIEW || kind == CAMERA_OUTPUT_DEPTH;
          }
          if (!takes) continue;
          CVPixelBufferPoolRef pool = (CVPixelBufferPoolRef)output[@"BufferPool"];
          FrameHandler emit = output[@"PixelBufferHandler"];
          CVPixelBufferRef pixel = NULL;
          long long t_p0 = camperf_ns();
          if (CVPixelBufferPoolCreatePixelBuffer(NULL, pool, &pixel))
            continue;
          long long t_p1 = camperf_ns();
          bool filled;
          if (kind == CAMERA_OUTPUT_DEPTH) {
            filled = fill_depth(pixel, [output[@"PixelFormat"] unsignedIntValue]);
          } else {
            filled = fill_nv12(pixel, buf + sizeof(int64_t), size.width, size.height);
          }
          long long t_f1 = camperf_ns();
          if (!filled) {
            CVPixelBufferRelease(pixel);
            continue;
          }
          if (kind != CAMERA_OUTPUT_DEPTH) {
            CVBufferSetAttachment(pixel, kCVImageBufferYCbCrMatrixKey,
                                  kCVImageBufferYCbCrMatrix_ITU_R_601_4,
                                  kCVAttachmentMode_ShouldPropagate);
          }
          CVBufferSetAttachment(pixel, CFSTR("MetadataDictionary"),
                                (CFTypeRef)metadata, kCVAttachmentMode_ShouldPropagate);
          if (kind == CAMERA_OUTPUT_PREVIEW && !still && tag == 0)
            __atomic_fetch_add(&idroidPreviewProduced, 1, __ATOMIC_RELAXED);
          long long t_e0 = camperf_ns();
          emit(pixel, pts);
          long long t_e1 = camperf_ns();
          if (!still && tag == 0 && kind == CAMERA_OUTPUT_PREVIEW) {
            camperf("P n=%d mono=%lld ts=%lld pts=%lld/%d %ux%u dst=%zux%zu rtag=%.2f body=%.2f pool=%.2f fill=%.2f emit=%.2f age_rx=%.1f age_emit=%.1f cm_now=%lld pd=%d q=%lld/%lld",
                    ++perfFrames, t_got, (long long)timestamp, (long long)pts.value, pts.timescale,
                    size.width, size.height,
                    CVPixelBufferGetWidthOfPlane(pixel, 0), CVPixelBufferGetHeightOfPlane(pixel, 0),
                    camperf_ms(t_tag1 - t_tag0), camperf_ms(t_got - t_tag1),
                    camperf_ms(t_p1 - t_p0), camperf_ms(t_f1 - t_p1),
                    camperf_ms(t_e1 - t_e0), camperf_ms(t_got - captureMono),
                    camperf_ms(t_e1 - captureMono), perfNowCm, perfDropped,
                    __atomic_load_n(&idroidPreviewProduced, __ATOMIC_RELAXED),
                    __atomic_load_n(&idroidPreviewConsumed, __ATOMIC_RELAXED));
          }
          if (output == outputs.firstObject)
            count++;
          CVPixelBufferRelease(pixel);
        }
      }
    }
  }
  [pendingMetadata release];
  camperf("P end n=%d", perfFrames);
  free(buf);
  close(fd);
  int staleControl = -1;
  pthread_mutex_lock(&state->lock);
  if (state->session == session) {
    if (state->control) {
      staleControl = state->control - 1;
      state->control = 0;
    }
    state->hasStillOutput = false;
  }
  state->hasPumpThread = false;
  state->pumping = false;
  pthread_cond_broadcast(&state->done);
  pthread_mutex_unlock(&state->lock);
  if (staleControl >= 0) close(staleControl);
  fprintf(stderr, "camera-provider stopped after %d frames\n", count);
  CFRelease(stream);
}
static int start_stream(CFTypeRef stream) {
  struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
  pthread_mutex_lock(&state->lock);
  if (state->control) {
    pthread_mutex_unlock(&state->lock);
    return 0;
  }
  if (state->pumping && state->hasPumpThread &&
      pthread_equal(pthread_self(), state->pumpThread)) {
    pthread_mutex_unlock(&state->lock);
    return -12780;
  }
  while (state->pumping)
    pthread_cond_wait(&state->done, &state->lock);
  if (state->control) {
    pthread_mutex_unlock(&state->lock);
    return 0;
  }
  NSDictionary *props = state->properties;
  NSMutableArray *outputs = [NSMutableArray array];
  BOOL hasStillOutput = NO;
  for (NSString *name in state->videoOutputs) {
    if (![props[@"VideoOutputsEnabled"][name] boolValue])
      continue;
    id block = props[@"VideoOutputHandlers"][name][@"PixelBufferHandler"];
    id pool = props[@"VideoOutputConfigurations"][name][@"BufferPool"];
    int kind = output_kind(name);
    if (!block || block == [NSNull null] || !pool) {
      if (kind == CAMERA_OUTPUT_STILL || [name isEqualToString:@"PrimaryScaler"]) {
        pthread_mutex_unlock(&state->lock);
        return -12780;
      }
      fprintf(stderr,
              "camera-provider: enabled output %s has no PixelBufferHandler/BufferPool; skipped\n",
              name.UTF8String);
      continue;
    }
    uint32_t pixelFormat = 0;
    CFDictionaryRef attributes =
        CVPixelBufferPoolGetPixelBufferAttributes((CVPixelBufferPoolRef)pool);
    if (attributes) {
      id value = (id)CFDictionaryGetValue(attributes, kCVPixelBufferPixelFormatTypeKey);
      if ([value isKindOfClass:[NSNumber class]]) pixelFormat = [value unsignedIntValue];
    }
    hasStillOutput |= kind == CAMERA_OUTPUT_STILL;
    [outputs addObject:@{@"Name" : name,
                         @"Kind" : @(kind),
                         @"BufferPool" : pool,
                         @"PixelBufferHandler" : block,
                         @"PixelFormat" : @(pixelFormat)}];
  }
  if (!outputs.count) {
    pthread_mutex_unlock(&state->lock);
    return -12780;
  }
  CFStringRef port = state->port;
  const char *device = state->device;
  uint64_t expectedSession = state->session;
  pthread_mutex_unlock(&state->lock);

  int fd = open(device, O_RDWR | O_CLOEXEC);
  if (fd < 0) {
    perror("camera-provider open");
    return -12780;
  }
  int control = fcntl(fd, F_DUPFD_CLOEXEC, 0);
  if (control < 0) {
    close(fd);
    return -12780;
  }

  pthread_mutex_lock(&state->lock);
  if (state->control || state->session != expectedSession) {
    int alreadyRunning = state->control != 0;
    pthread_mutex_unlock(&state->lock);
    close(control);
    close(fd);
    return alreadyRunning ? 0 : -12780;
  }
  while (state->pumping)
    pthread_cond_wait(&state->done, &state->lock);
  if (state->control || state->session != expectedSession) {
    int alreadyRunning = state->control != 0;
    pthread_mutex_unlock(&state->lock);
    close(control);
    close(fd);
    return alreadyRunning ? 0 : -12780;
  }
  uint64_t session = ++state->session;
  state->hasStillOutput = hasStillOutput;
  state->control = control + 1;
  state->pumping = true;
  state->hasPumpThread = false;
  CFRetain(stream);
  pthread_mutex_unlock(&state->lock);
  dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT, 0),
                 ^{
                   pump(stream, fd, session, outputs, port);
                 });
  return 0;
}

static void stream_dispose(CFTypeRef o) {
  stop_stream(o);
  struct StreamState *state = CMBaseObjectGetDerivedStorage(o);
  [state->properties release];
  state->properties = nil;
  [state->videoOutputs release];
  state->videoOutputs = nil;
  if (state->port) CFRelease(state->port);
  if (state->unique) CFRelease(state->unique);
  state->port = state->unique = NULL;
  if (state->lockInit) {
    pthread_cond_destroy(&state->done);
    pthread_mutex_destroy(&state->lock);
    state->lockInit = false;
  }
}
static int stop(CFTypeRef o) {
  (void)o;
  return 0;
}
struct StreamMethods {
  uintptr_t version;
  int (*start)(CFTypeRef);
  int (*stop)(CFTypeRef);
  void *reserved[21];
};
static const struct StreamMethods stream_methods = {
    1, start_stream, stop_stream, {0}};
static const uintptr_t device_methods[24] = {1};
static const struct Base stream_base = {.version = 1,
                                        .storage = sizeof(struct StreamState),
                                        .copy = stream_copy,
                                        .finalize = stream_dispose,
                                        .set = set,
                                        .invalidate = stop_stream};
static const struct Table stream_table = {NULL, &stream_base, &stream_methods};
static int device_copy(CFTypeRef o, CFStringRef k, CFAllocatorRef a,
                       CFTypeRef *out) {
  (void)a;
  *out = NULL;
  if (CFEqual(k, CFSTR("SupportedPropertiesDictionary")))
    *out = CFRetain((CFTypeRef) @{
      @"StreamArray" : [NSDictionary dictionary],
      @"Clock" : [NSDictionary dictionary]
    });
  else if (CFEqual(k, CFSTR("Clock")))
    *out = CFRetain(CMClockGetHostTimeClock());
  else if (CFEqual(k, CFSTR("StreamArray")))
    *out = CFRetain(*(CFArrayRef *)CMBaseObjectGetDerivedStorage(o));
  return *out ? 0 : -12784;
}
static void dispose(CFTypeRef dev) {
  CFArrayRef arr = *(CFArrayRef *)CMBaseObjectGetDerivedStorage(dev);
  if (arr)
    CFRelease(arr);
}
static const struct Base dev_base = {.version = 1,
                                     .storage = sizeof(CFArrayRef),
                                     .copy = device_copy,
                                     .invalidate = stop,
                                     .finalize = dispose};
static const struct Table dev_table = {NULL, &dev_base, device_methods};
int ISPCaptureDeviceCreate(CFAllocatorRef alloc, CFTypeRef deviceID,
                           CFTypeRef *out) {
  (void)deviceID;
  idroid_install_camera_hooks();
  NSDictionary *profile = [NSDictionary dictionaryWithContentsOfFile:
      @"/System/Library/PrivateFrameworks/CMCapture.framework/D27/AVCaptureSession.plist"];
  NSMutableArray *streams = [NSMutableArray array];
  NSArray *devices = profile[@"AVCaptureDevices"];
  for (NSDictionary *device in devices) {
    NSString *name = device[@"uniqueName"];
    if (![name isKindOfClass:[NSString class]]) continue;
    // fwprep names each prepared device's stream; a profile prepared before it did, by name.
    int kind = [device[@"iDroidStream"] intValue];
    if (!kind && [name isEqualToString:@"Front Camera"]) kind = 7;
    if (!kind && [name isEqualToString:@"Back Camera"]) kind = 5;
    const char *path = kind == 5 ? "/dev/idroid-camera-stream"
                     : kind == 6 ? "/dev/idroid-camera-ultrawide-stream"
                     : kind == 7 ? "/dev/idroid-camera-front-stream" : NULL;
    if (!path) continue;
    BOOL front = kind == 7;
    NSString *port = device[@"iDroidPortType"];
    if (![port isKindOfClass:[NSString class]])
      port = front ? @"PortTypeFront" : kind == 6 ? @"PortTypeBackSuperWide" : @"PortTypeBack";
    NSDictionary *formats = device[@"MultiStream"][@"FigCaptureStreamFormats"];
    // Prepared profiles have one physical stream format per wide-angle lens.
    NSDictionary *format = formats.count == 1 ? [formats allValues].firstObject : nil;
    if (!format) continue;
    CFTypeRef stream = NULL;
    int err = CMDerivedObjectCreate(alloc, &stream_table, FigCaptureStreamGetClassID(), &stream);
    if (err) return err;
    struct StreamState *state = CMBaseObjectGetDerivedStorage(stream);
    pthread_mutex_init(&state->lock, NULL);
    pthread_cond_init(&state->done, NULL);
    state->lockInit = true;
    state->width = [format[@"SensorWidth"] intValue];
    state->height = [format[@"SensorHeight"] intValue];
    preview_dimensions(state->width, state->height, &state->previewWidth, &state->previewHeight);
    state->front = front;
    state->device = path;
    state->port = CFRetain((CFStringRef)port);
    state->unique = CFRetain((CFStringRef)name);
    state->properties = [device[@"iDroidLensProperties"] mutableCopy];
    id configuredOutputs = device[@"iDroidVideoOutputs"];
    NSArray *requestedOutputs =
        [configuredOutputs isKindOfClass:[NSArray class]] && [configuredOutputs count]
            ? configuredOutputs
            : @[ @"PrimaryScaler", @"StillImage" ];
    NSMutableArray *outputs = [NSMutableArray array];
    for (id output in requestedOutputs)
      if ([output isKindOfClass:[NSString class]] && [output length])
        [outputs addObject:output];
    state->videoOutputs = [(outputs.count ? outputs : @[ @"PrimaryScaler", @"StillImage" ]) copy];
    [streams addObject:(id)stream];
    CFRelease(stream);
  }
  if (!streams.count) return -12780;
  int err = CMDerivedObjectCreate(alloc, &dev_table, FigCaptureDeviceGetClassID(), out);
  if (!err)
    *(CFArrayRef *)CMBaseObjectGetDerivedStorage(*out) = CFArrayCreateCopy(alloc, (CFArrayRef)streams);
  fprintf(stderr, "camera-provider create %d\n", err);
  return err;
}
