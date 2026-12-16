// SPDX-License-Identifier: GPL-3.0-or-later
#import <Foundation/Foundation.h>
#import <Accelerate/Accelerate.h>
#import <VideoToolbox/VideoToolbox.h>
#import <objc/runtime.h>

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
  vImage_YpCbCrToARGB _videoInfo;
  BOOL _videoReady;
}
- (CMSampleBufferRef)copyPreview:(CMSampleBufferRef)sample image:(CVPixelBufferRef)source;
@end

// Full-range and video-range NV12 (the Camera2 provider's 420f/420v streams) converted with
// Accelerate's SIMD vImage code: this runs on the guest CPU every preview frame, so
// replacing the VideoToolbox pixel transfer with the vectorized path cuts its cost. Other
// layouts still use VTPixelTransferSession below.
static bool preview_vimage_nv12(CVPixelBufferRef source, CVPixelBufferRef image,
                                vImage_YpCbCrToARGB *fullInfo, BOOL *fullReady,
                                vImage_YpCbCrToARGB *videoInfo, BOOL *videoReady) {
  OSType type = CVPixelBufferGetPixelFormatType(source);
  bool full;
  if (type == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange) full = true;
  else if (type == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange) full = false;
  else return false;
  if (CVPixelBufferGetPlaneCount(source) != 2) return false;
  vImage_YpCbCrToARGB *info = full ? fullInfo : videoInfo;
  BOOL *ready = full ? fullReady : videoReady;
  if (!*ready) {
    vImage_YpCbCrPixelRange range;
    if (full) {
      vImage_YpCbCrPixelRange r = {0, 128, 255, 255, 255, 1, 255, 0};
      range = r;
    } else {
      vImage_YpCbCrPixelRange r = {16, 128, 235, 240, 235, 16, 240, 16};
      range = r;
    }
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
  bool converted = preview_vimage_nv12(source, image, &_fullInfo, &_fullReady,
                                       &_videoInfo, &_videoReady);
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

static void renderPreview(id sink, SEL selector, CMSampleBufferRef sample, id input) {
  CMSampleBufferRef copy = NULL;
  if (sample) {
    CVPixelBufferRef source = CMSampleBufferGetImageBuffer(sample);
    OSType format = source ? CVPixelBufferGetPixelFormatType(source) : 0;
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
  renderSample(sink, selector, copy ?: sample, input);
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
