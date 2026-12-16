# Camera2 capture on the D27 guest

Build the arm64e guest provider with `scripts/build-camera.sh` before
`scripts/build-apk.sh`. The APK carries the provider. Before booting a new or
existing firmware root, the app enumerates front and rear Camera2 YUV outputs.
fwprep configures the D27 capture profile from that root, installs the provider
and publishes its IOKit services. The app keeps the profile found on first setup alongside the
configured file so later upgrades can regenerate either lens. It selects JPEG
when the guest user has not previously chosen an encoding. A first camera request prompts for
Android camera access.

The bridge sends NV12 preview and still buffers over a local socket. If Camera2
rejects the paired streams, it uses preview frames for still capture. The guest
preview sink converts NV12 without changing other compositor layers.

On a foreground device, close the guest Camera and run
`python3 spikes/camera/test-stream.py --package dev.idroid.panel` to exercise
the two Android streams and reopen the first available lens.

## Outputs and stream protocol

The provider advertises these FigCaptureStream outputs by default (a profile device may override
the list with an `iDroidVideoOutputs` array):

- `PrimaryScaler`: preview NV12 frames (camera socket tag 0).
- `StillImage`: still NV12 frames (tag 1), triggered by the one-byte shutter command.
- `Movie`: paired movie frames. Until CameraLink sends a dedicated tag-2 movie stream, the
  provider forwards preview tag-0 frames (scaled to the output's buffer pool). A tag-2 record is
  `uint8 2, uint16 width, uint16 height, int64 timestamp, NV12`.
- `Metadata`: a metadata-bearing output; if cameracaptured configures it with a
  `PixelBufferHandler` it receives preview frames with the merged `MetadataDictionary`
  attachment. Other handler forms are skipped rather than failing the stream.
- `Depth` (and configured names containing `Depth`, `DepthData`, `PointCloud` or `Disparity`):
  a synthetic 2 m depth plane in the pool's `hdep` or `f32d` format. It is generated in the
  guest from each preview frame, not read from Android depth hardware.

The camera socket keeps the existing 16-byte preview/still dimension header and tags 0/1.
CameraLink now precedes each frame with a tag-3 metadata record:
`uint8 3, int64 timestamp, uint32 length, UTF-8 JSON` (kind, timestamp, width, height, rotation).
The provider retains the latest dictionary and copies it into each frame's
`MetadataDictionary` attachment together with `PortType`.
