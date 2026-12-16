// SPDX-License-Identifier: GPL-3.0-or-later
#import <Foundation/Foundation.h>
#import <Accelerate/Accelerate.h>
#import <VideoToolbox/VideoToolbox.h>
#import <CoreMedia/CMSync.h>
#import <objc/runtime.h>

#include "camperf.h"

extern volatile long long idroidPreviewProduced;
extern volatile long long idroidPreviewConsumed;

// The D27 camera graph uses this helper to copy timing and sample metadata when
// a node replaces an image. It also updates the caller's cached format description.
extern OSStatus BWCMSampleBufferCreateCopyWithNewPixelBuffer(
    CMSampleBufferRef sample, CVPixelBufferRef image, CMVideoFormatDescriptionRef *format,
    CMSampleBufferRef *copy);

@interface IDroidPreviewConverter : NSObject {
  VTPixelTransferSessionRef _transfer;
  CVPixelBufferPoolRef _pool;
  CMVideoFormatDescriptionRef _format;
  size_t _width, _height;
  vImage_YpCbCrToARGB _fullInfo;
  BOOL _fullReady;
}
- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source;
@end

// Full-range NV12 (the Camera2 provider's 420f stream) converted with Accelerate's
// SIMD vImage code: this runs on the guest CPU every preview frame, so replacing the
// VideoToolbox pixel transfer with the vectorized path cuts its cost. Video-range and
// other layouts still use VTPixelTransferSession below.
static bool preview_vimage_nv12(CVPixelBufferRef source, CVPixelBufferRef image,
                                vImage_YpCbCrToARGB *info, BOOL *ready) {
  if (CVPixelBufferGetPixelFormatType(source) != kCVPixelFormatType_420YpCbCr8BiPlanarFullRange ||
      CVPixelBufferGetPlaneCount(source) != 2) return false;
  if (!*ready) {
    vImage_YpCbCrPixelRange range = {0, 128, 255, 255, 255, 1, 255, 0};
    if (vImageConvert_YpCbCrToARGB_GenerateConversion(kvImage_YpCbCrToARGBMatrix_ITU_R_601_4,
            &range, info, kvImage420Yp8_CbCr8, kvImageARGB8888, kvImageNoFlags) != kvImageNoError)
      return false;
    *ready = YES;
  }
  if (CVPixelBufferLockBaseAddress(source, kCVPixelBufferLock_ReadOnly)) return false;
  if (CVPixelBufferLockBaseAddress(image, 0)) { CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly); return false; }
  vImage_Buffer yp = {CVPixelBufferGetBaseAddressOfPlane(source, 0),
                      CVPixelBufferGetHeightOfPlane(source, 0), CVPixelBufferGetWidthOfPlane(source, 0),
                      CVPixelBufferGetBytesPerRowOfPlane(source, 0)};
  vImage_Buffer cbcr = {CVPixelBufferGetBaseAddressOfPlane(source, 1),
                        CVPixelBufferGetHeightOfPlane(source, 1), CVPixelBufferGetWidthOfPlane(source, 1),
                        CVPixelBufferGetBytesPerRowOfPlane(source, 1)};
  vImage_Buffer out = {CVPixelBufferGetBaseAddress(image),
                       CVPixelBufferGetHeight(image), CVPixelBufferGetWidth(image),
                       CVPixelBufferGetBytesPerRow(image)};
  // vImage names this ARGB8888 (bytes A,R,G,B on the guest); the compositor asks for
  // kCVPixelFormatType_32BGRA (bytes B,G,R,A). Reverse the channels explicitly.
  const uint8_t permute[4] = {3, 2, 1, 0};
  vImage_Error err = vImageConvert_420Yp8_CbCr8ToARGB8888(&yp, &cbcr, &out, info, permute, 255, kvImageNoFlags);
  CVPixelBufferUnlockBaseAddress(image, 0);
  CVPixelBufferUnlockBaseAddress(source, kCVPixelBufferLock_ReadOnly);
  return err == kvImageNoError;
}

@implementation IDroidPreviewConverter
- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source {
  size_t width = CVPixelBufferGetWidth(source), height = CVPixelBufferGetHeight(source);
  if (!_transfer && VTPixelTransferSessionCreate(NULL, &_transfer)) return NULL;
  if (!_pool || width != _width || height != _height) {
    NSDictionary *attributes = @{(id)kCVPixelBufferWidthKey: @(width),
                                 (id)kCVPixelBufferHeightKey: @(height),
                                 (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA),
                                 (id)kCVPixelBufferIOSurfacePropertiesKey: [NSDictionary dictionary]};
    CVPixelBufferPoolRef pool = NULL;
    if (CVPixelBufferPoolCreate(NULL, NULL, (CFDictionaryRef)attributes, &pool)) return NULL;
    if (_pool) CVPixelBufferPoolRelease(_pool);
    _pool = pool;
    _width = width;
    _height = height;
  }

  CVPixelBufferRef image = NULL;
  if (CVPixelBufferPoolCreatePixelBuffer(NULL, _pool, &image)) return NULL;
  CMSampleBufferRef copy = NULL;
  bool converted = preview_vimage_nv12(source, image, &_fullInfo, &_fullReady);
  if (converted || !VTPixelTransferSessionTransferImage(_transfer, source, image))
    BWCMSampleBufferCreateCopyWithNewPixelBuffer(sample, image, &_format, &copy);
  CVPixelBufferRelease(image);
  return copy;
}

- (void)dealloc {
  if (_format) CFRelease(_format);
  if (_pool) CVPixelBufferPoolRelease(_pool);
  if (_transfer) {
    VTPixelTransferSessionInvalidate(_transfer);
    CFRelease(_transfer);
  }
  [super dealloc];
}
@end

static void (*renderSample)(id, SEL, CMSampleBufferRef, id);
static char converterKey;

static long long renderLastNs;
static long long renderSkipped;

static void renderPreview(id sink, SEL selector, CMSampleBufferRef sample, id input) {
  CMSampleBufferRef copy = NULL;
  CVPixelBufferRef source = NULL;
  int64_t wireTs = -1;
  long long t0 = camperf_ns();
  if (sample) {
    source = CMSampleBufferGetImageBuffer(sample);
    OSType format = source ? CVPixelBufferGetPixelFormatType(source) : 0;
    // Bound preview latency: the camera graph can deliver faster than the layer's
    // consumer (display/compositor under CPU contention), and its queue keeps every
    // frame, so end-to-end lag grows to seconds. Drop frames already older than a
    // small multiple of the pipeline baseline; when a newer frame is rendered the
    // skipped ones are gone and only fresh frames remain. A lone frame (paused
    // preview) is still drawn because no recent render marks the stream inactive.
    bool nv12 = format == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange ||
                format == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange;
    if (nv12) __atomic_fetch_add(&idroidPreviewConsumed, 1, __ATOMIC_RELAXED);
    CMTime sbPts0 = CMSampleBufferGetPresentationTimeStamp(sample);
    CMTime cmNow0 = CMClockGetTime(CMClockGetHostTimeClock());
    double age0 = CMTIME_IS_VALID(sbPts0)
                      ? CMTimeGetSeconds(CMTimeSubtract(cmNow0, sbPts0)) * 1000.0 : -1.0;
    if (nv12 && age0 > 500.0 && renderLastNs && t0 - renderLastNs < 5000000000LL) {
      ++renderSkipped;
      if (renderSkipped <= 5 || (renderSkipped % 50) == 0)
        camperf("PC skip n=%lld age=%.0f mono=%lld", renderSkipped, age0, t0);
      return;
    }
    if (source) {
      CFTypeRef md = CVBufferGetAttachment(source, CFSTR("MetadataDictionary"), NULL);
      if (md && CFGetTypeID(md) == CFDictionaryGetTypeID()) {
        id tsObj = [(NSDictionary *)md objectForKey:@"timestamp"];
        if ([tsObj respondsToSelector:@selector(longLongValue)]) wireTs = [tsObj longLongValue];
      }
    }
    if (format == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange ||
        format == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange) {
      IDroidPreviewConverter *converter = objc_getAssociatedObject(sink, &converterKey);
      if (!converter) {
        converter = [[IDroidPreviewConverter alloc] init];
        objc_setAssociatedObject(sink, &converterKey, converter, OBJC_ASSOCIATION_RETAIN);
        [converter release];
      }
      copy = [converter copyPreview:sample image:source];
    }
  }
  long long t1 = camperf_ns();
  renderSample(sink, selector, copy ?: sample, input);
  long long t2 = camperf_ns();
  if (source) {
    static int64_t frames;
    renderLastNs = camperf_ns();
    ++frames;
    CMSampleBufferRef sb = copy ?: sample;
    CMTime sbPts = CMSampleBufferGetPresentationTimeStamp(sb);
    CMTime cmNow = CMClockGetTime(CMClockGetHostTimeClock());
    double ageCm = CMTIME_IS_VALID(sbPts) ? CMTimeGetSeconds(CMTimeSubtract(cmNow, sbPts)) * 1000.0 : -1.0;
    camperf("PC n=%lld ts=%lld mono=%lld src=%zux%zu conv=%.2f render=%.2f age=%.1f pts=%lld/%d age_cm=%.1f prod=%lld cons=%lld",
            frames, (long long)wireTs, t2, CVPixelBufferGetWidth(source), CVPixelBufferGetHeight(source),
            camperf_ms(t1 - t0), camperf_ms(t2 - t1),
            wireTs > 0 ? camperf_ms(t2 - wireTs) : -1.0,
            (long long)sbPts.value, sbPts.timescale, ageCm,
            __atomic_load_n(&idroidPreviewProduced, __ATOMIC_RELAXED),
            __atomic_load_n(&idroidPreviewConsumed, __ATOMIC_RELAXED));
  }
  if (copy) CFRelease(copy);
}

// Primary preview, thumbnails and capture outputs share upstream buffers. Convert
// at the image queue boundary so the compositor can keep its normal wallpaper path.
// Every image queue sink is converted, not only the stock Camera's preview layer
// (AVSpatialOverCaptureVideoPreviewLayer): another app's preview layer (Magnifier, the
// document scanner) is a sink with another ID, and drew the NV12 buffer black.
__attribute__((constructor)) static void installPreviewConversion(void) {
  Class sink = NSClassFromString(@"BWImageQueueSinkNode");
  Method render = class_getInstanceMethod(sink, NSSelectorFromString(@"renderSampleBuffer:forInput:"));
  if (render)
    renderSample = (void *)method_setImplementation(render, (IMP)renderPreview);
}
