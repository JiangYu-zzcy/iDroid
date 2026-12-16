// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.graphics.Rect;
import android.util.Range;
import android.hardware.display.DisplayManager;
import android.content.Context;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONException;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final String ENABLED = "iphone_camera_enabled";
    static final String HAS_WIDE = "camera_has_ultra_wide";
    static final String PREFER_WIDE = "iphone_prefer_ultra_wide";
    static final String DIAGNOSTICS = "camera_diagnostics";
    /** Per-frame camera timing logs (logcat iDroidCamPerf and guest camperf.log) are opt-in. */
    static boolean diagnostics(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(DIAGNOSTICS, false);
    }
    static void setDiagnostics(Context c, boolean on) {
        c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(DIAGNOSTICS, on).apply();
    }
    static final int REQUEST = 71;
    private final Activity activity;
    private final boolean diag;
    private final HandlerThread thread = new HandlerThread("camera-frames");
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket");
    private final Handler sender;
    private static final class Client {
        final LocalSocket socket;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        int pendingPreviewShots;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        Size sentPreview, sentStill;
        Client(LocalSocket socket, boolean front, boolean wide) {
            this.socket = socket;
            this.front = front;
            this.wide = wide;
        }
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private volatile boolean closed;
    private volatile boolean paused;
    private boolean requestingPermission; // UI thread only
    /** Android's camera went from under an open stream: open it again on the next resume. */
    private volatile boolean lost;
    private Client activeClient;
    /** Camera handler only. Counts the opens and releases: a callback of an earlier one is stale. */
    private int generation;
    /** Timed retries, and hardware errors, since the last frame or resume. */
    private volatile int retries, errors;
    private static final int LIMIT = 5;
    private final Runnable retry = this::recover;
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        // Any camera: with no concurrent cameras, letting another one go frees ours too.
        @Override public void onCameraAvailable(String id) { recover(); }
        @Override public void onCameraAccessPrioritiesChanged() { recover(); }
    };
    private CameraDevice camera;
    private ImageReader reader;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    private int copyRotation;
    private Rect activeArray;
    private int sensorOrientation = 90;
    private Range<Integer> fpsRange;
    private MeteringRectangle[] meteringRegions;
    private Integer lastAfState, lastAeState;
    private Float lastFocusDistance;

    /** Logs changed 3A state, lens focus distance and exposure; handler thread only. */
    private void logResult(String what, TotalCaptureResult result) {
        if (result == null) return;
        Integer af = result.get(CaptureResult.CONTROL_AF_STATE);
        Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
        Float fd = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
        boolean afCh = af != null && !af.equals(lastAfState);
        boolean aeCh = ae != null && !ae.equals(lastAeState);
        boolean fdCh = fd != null && (lastFocusDistance == null || Math.abs(fd - lastFocusDistance) > 0.02f);
        if (!afCh && !aeCh && !fdCh) return;
        lastAfState = af != null ? af : lastAfState;
        lastAeState = ae != null ? ae : lastAeState;
        if (fd != null) lastFocusDistance = fd;
        Log.i("iDroidCamera", what + " af=" + af + " ae=" + ae + " fd=" + fd +
              " lens=" + result.get(CaptureResult.LENS_STATE) +
              " exp=" + result.get(CaptureResult.SENSOR_EXPOSURE_TIME) +
              " iso=" + result.get(CaptureResult.SENSOR_SENSITIVITY));
    }

    private final CameraCaptureSession.CaptureCallback previewCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
            logResult("frame", result);
            checkStill(result, "frame");
        }
        @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
            Log.w("iDroidCamera", "preview request failed reason=" + (failure != null ? failure.getReason() : -1));
        }
    };

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        this.diag = diagnostics(activity);
        // The guest camera provider checks this file before writing camperf.log; keep it in
        // step with the setting so diagnostics are off by default on a normal boot.
        File camperfFlag = new File(Kernel.home(activity), "root/private/var/mobile/Media/iDroidCameraPerf");
        try {
            if (diag) {
                File parent = camperfFlag.getParentFile();
                if (parent != null) parent.mkdirs();
                camperfFlag.createNewFile();
            } else {
                camperfFlag.delete();
                new File(Kernel.home(activity), "root/private/var/tmp/camperf.log").delete();
            }
        } catch (IOException e) {
            Log.w("iDroidCamera", "camera diagnostics flag: " + e);
        }
        path = new File(Kernel.home(activity), "camera.sock");  // beside the root: where ikernel looks
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.registerAvailabilityCallback(availability, handler);
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        new Thread(this::serve, "camera-link").start();
    }

    private void serve() {
        while (!closed) {
            try {
                LocalSocket peer = listener.accept();
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            } catch (IOException e) {
                if (!closed) Log.w("iDroidCamera", "Capture listener closed", e);
            }
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        try (LocalSocket socket = peer) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket.setSoTimeout(5000);
            int mode = socket.getInputStream().read();
            if (mode != 5 && mode != 6 && mode != 7) return;
            socket.setSoTimeout(0);
            client = new Client(socket, mode == 7, mode == 6);
            Client previous;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
            }
            if (previous != null) {
                // The replacement may leave before open() releases the old camera.
                handler.post(() -> releaseCameraIf(previous));
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            while (socket.getInputStream().read() == 1)
                handler.post(() -> captureStill(active));
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) current = null;
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
    }

    private void startWhenAllowed(Client client) {
        if (closed || paused || current != client || requestingPermission) return;
        if (granted()) handler.post(() -> open(client));
        else if (!client.asked) {
            client.asked = requestingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
        }
    }

    private boolean granted() {
        return activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    void permissionResult(boolean allowed) {
        requestingPermission = false;
        Client client = current;
        if (closed || client == null) return;
        client.asked = true;
        if (allowed) handler.post(() -> open(client));
        // A denial must not cut the guest socket. The user can grant access in Android
        // settings and return to the same preview without relaunching Camera.
        else if (!paused) android.widget.Toast.makeText(activity, R.string.camera_permission_off,
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void open(Client client) {
        if (closed || paused || current != client || !granted()) return;
        releaseCamera();
        lost = false;
        handler.removeCallbacks(retry);
        final int opened = generation;
        activeClient = client;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { disconnect(client.socket); return; }
        try {
            int facing = client.front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(facing).equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                Size[] sizes = yuvSizes(info);
                if (sizes == null || stillSize(activity, info, sizes) == null) continue;
                // Some guests offer only 1x and 2x even when the profile has both lenses.
                // Use the same logical camera for preview and stills. A stale preference
                // must never prevent the ordinary back stream from opening.
                boolean preferWide = !client.front && Device.current(activity) == Device.PHONE
                        && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
                Float zoom = client.wide || preferWide ? widestZoom(info) : null;
                if (client.wide && zoom == null) continue;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                sensorOrientation = mount == null ? 90 : mount;
                activeArray = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                fpsRange = preferredFpsRange(info);
                meteringRegions = null;
                lastAfState = null; lastAeState = null; lastFocusDistance = null;
                int[] afModes = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                int afFlags = 0;
                if (afModes != null) for (int m : afModes) if (m >= 0 && m < 31) afFlags |= 1 << m;
                Log.i("iDroidCamera", "chars id=" + id + " active=" + (activeArray != null ? activeArray.toShortString() : "null") +
                      " orient=" + sensorOrientation + " zoom=" + zoom + " maxAf=" + info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) +
                      " maxAe=" + info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) + " afModes=" + afFlags +
                      " afDist=" + info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) +
                      " sensor=" + info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE));
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                final Runnable openTimeout = () -> {
                    if (opened != generation || current != client || closed || paused || camera != null) return;
                    Log.w("iDroidCamera", "camera open timeout");
                    disconnect(client.socket);
                };
                handler.postDelayed(openTimeout, 5000);
                manager.openCamera(id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        handler.removeCallbacks(openTimeout);
                        if (opened != generation || current != client || closed || paused) {
                            device.close();
                            return;
                        }
                        camera = device;
                        cameraRotation = rotation;
                        zoomRatio = zoom;
                        copyRotation = softwareRotation;
                        startPreview(client, sizes, info);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        handler.removeCallbacks(openTimeout);
                        if (opened != generation) { device.close(); return; }
                        if (camera == device) releaseCamera();
                        else device.close();
                        Log.w("iDroidCamera", "Android took the camera away");
                        lose();  // the guest stays: iOS does not reconnect a cut stream
                    }
                    @Override public void onError(CameraDevice device, int error) {
                        handler.removeCallbacks(openTimeout);
                        if (opened != generation) { device.close(); return; }
                        Log.w("iDroidCamera", "Camera error " + error);
                        if (camera == device) releaseCamera();
                        else device.close();
                        if (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE) errors++;
                        lose();
                    }
                }, handler);
                return;
            }
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
            if (e instanceof CameraAccessException) {  // in use elsewhere, for now
                lose();
                return;
            }
        }
        disconnect(client.socket);
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size previewSize(Context context, Size[] sizes) {
        int w = 0, h = 0;
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode mode = display.getMode();
            w = mode.getPhysicalWidth();
            h = mode.getPhysicalHeight();
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        // Cap preview at 720p on devices with about 4 GB of RAM. This cuts the YUV data
        // Camera2 sends through the HAL and into the guest.
        boolean lowMemory = lowMemory(context);
        int maxLongSide = lowMemory ? 1280 : 1920;
        int maxShortSide = lowMemory ? 720 : 1080;
        Size selected = selectSize(sizes, Math.min(maxLongSide, Math.max(w, h)),
                                   Math.min(maxShortSide, Math.min(w, h)));
        if (selected != null || !lowMemory) return selected;
        // Some cameras have no YUV mode at or below 720p. Use the usual limit for those cameras.
        return selectSize(sizes, Math.min(1920, Math.max(w, h)),
                          Math.min(1080, Math.min(w, h)));
    }

    private static boolean lowMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        // Android reports about 3.5 to 3.9 GiB on a 4 GB device. Respect its low-memory warning
        // on larger devices too.
        return info.lowMemory || (info.totalMem > 0 && info.totalMem <= 5L * 1024 * 1024 * 1024);
    }

    private static boolean constrainedMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return info.totalMem > 0 && info.totalMem <= 9L * 1024 * 1024 * 1024;
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Reuse the preview stream for stills on 8 GB phones, falling
        // back to the smallest valid YUV size if no preview size fits the display.
        if (constrainedMemory(context)) {
            Size preview = previewSize(context, sizes);
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        return previewSize(context, sizes);
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    /**
     * The lowest CONTROL_ZOOM_RATIO of a camera whose range goes below 1x (a logical camera that
     * switches to its ultrawide lens there, as the S24 Ultra's back camera does at 0.6x), or null.
     */
    static Float widestZoom(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        android.util.Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null || range.getLower() == null || range.getLower() >= 0.95f) return null;
        return range.getLower();
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        return capabilities(context, false);
    }

    /**
     * The lenses the guest's D27 profile is prepared for: the first front and back cameras, and,
     * unless {@code noUltraWide}, the back camera again at its widest zoom ratio as "Back Ultra
     * Wide Camera" where that ratio is below 1x ({@link #widestZoom}).
     */
    static JSONObject capabilities(Context context, boolean noUltraWide) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                  facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
            String name = facing == CameraCharacteristics.LENS_FACING_FRONT ? "Front Camera" : "Back Camera";
            if (lenses.has(name)) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            JSONObject lens = new JSONObject();
            lens.put("width", still.getWidth()).put("height", still.getHeight());
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            if (physical != null && pixels != null && pixels.getWidth() > 0)
                lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
            if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
            if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
            Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (focus != null) lens.put("hasAutoFocus", focus > 0);
            lenses.put(name, lens);
            Float zoom = facing == CameraCharacteristics.LENS_FACING_BACK && !noUltraWide ? widestZoom(info) : null;
            if (zoom != null && !lenses.has(ULTRA_WIDE)) {
                // The logical camera's stream at its widest zoom: its size, and a focal length
                // scaled by the ratio. Aperture, pixel size and focus are the ultra wide sensor's
                // own where Camera2 names it (the widest of the physical cameras), else left out
                // rather than taken from the wide lens.
                JSONObject wide = new JSONObject();
                wide.put("width", still.getWidth()).put("height", still.getHeight());
                if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
                CameraCharacteristics ultra = widestPhysical(manager, info);
                if (ultra != null) {
                    float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                    SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                    Size uPixels = ultra.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                    Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                    if (uPhysical != null && uPixels != null && uPixels.getWidth() > 0)
                        wide.put("PixelSize", 1000.0 * uPhysical.getWidth() / uPixels.getWidth());
                    if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                    if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
                }
                lenses.put(ULTRA_WIDE, wide);
            }
        }
        return lenses;
    }

    /**
     * The physical camera behind a logical one with the shortest focal length, shorter than the
     * logical camera's own: its ultra wide sensor. Null where Camera2 names none (API < 28, a
     * camera that is not logical, or no physical camera wider than the logical one).
     */
    private static CameraCharacteristics widestPhysical(CameraManager manager, CameraCharacteristics logical) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        float[] own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float best = own != null && own.length > 0 ? own[0] : Float.MAX_VALUE;
        CameraCharacteristics widest = null;
        for (String id : logical.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (f != null && f.length > 0 && f[0] < best) {
                    best = f[0];
                    widest = c;
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        return widest;
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    /** The highest fixed 30 fps range the camera offers: steady frame timing for the preview. */
    private static Range<Integer> preferredFpsRange(CameraCharacteristics info) {
        Range<Integer>[] ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> best = null;
        if (ranges != null) {
            for (Range<Integer> r : ranges) {
                if (r.getLower() == 30000 && r.getUpper() == 30000) return r;
                if (r.getUpper() == 30000 && (best == null || r.getLower() > best.getLower())) best = r;
            }
            if (best == null)
                for (Range<Integer> r : ranges)
                    if (r.getUpper() <= 30000 && (best == null || r.getUpper() > best.getUpper())) best = r;
        }
        return best;
    }

    // Handler thread only: a still capture waiting for AF/AE to settle.
    private Client stillClient;
    private int stillGeneration;
    private boolean stillPending;
    private Runnable stillTimeout;

    /** Handler thread: finish a pending still once focus and exposure have settled. */
    private void checkStill(TotalCaptureResult result, String source) {
        if (!stillPending || result == null) return;
        Integer af = result.get(CaptureResult.CONTROL_AF_STATE);
        Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
        boolean focused = af != null && (af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED
                || af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                || af == CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED);
        boolean aeOk = ae != null && (ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED
                || ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED
                || ae == CameraMetadata.CONTROL_AE_STATE_LOCKED);
        if (!focused || !aeOk) return;
        stillPending = false;
        if (stillTimeout != null) handler.removeCallbacks(stillTimeout);
        Log.i("iDroidCamera", "still ready from " + source + " af=" + af + " ae=" + ae);
        takeStill(stillClient, stillGeneration);
    }

    private CaptureRequest.Builder builder(int template) throws CameraAccessException {
        return builder(template, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
    }

    private CaptureRequest.Builder builder(int template, int afMode) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        // Explicit 3A: the template's default AF mode is not to be relied on. Continuous
        // video AF scans smoothly without the still-photo flash/hunting behaviour; a fixed
        // 30 fps range keeps frame spacing steady instead of dropping to 15-24 fps.
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        builder.set(CaptureRequest.CONTROL_AF_MODE, afMode);
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO);
        if (fpsRange != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
        MeteringRectangle[] regions = meteringRegions;
        if (regions != null) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
        }
        return builder;
    }

    /** Tap in panel-normalized coordinates (0..1): move AF/AE to that point on the sensor. */
    void tapFocus(final float u, final float v) {
        handler.post(() -> handleTapFocus(u, v));
    }

    private void handleTapFocus(float u, float v) {
        if (closed || paused || current == null || session == null || reader == null || camera == null) return;
        Rect array = activeArray;
        if (array == null || array.width() <= 0 || array.height() <= 0) return;
        // The guest Camera app shows a 4:3 portrait viewfinder spanning the panel width,
        // starting about 8.5% down the panel. Taps on the shutter, zoom row and mode selector
        // must not move the focus/exposure point; only taps inside the viewfinder do.
        if (v < 0.085f || v > 0.700f) {
            Log.i("iDroidCamera", "tap ignored outside viewfinder " + u + "," + v);
            return;
        }
        float ur = Math.max(0f, Math.min(1f, u));
        float vr = Math.max(0f, Math.min(1f, (v - 0.085f) / 0.615f));
        if (current.front) ur = 1f - ur;
        float us, vs;
        switch (sensorOrientation) {
            case 90: us = vr; vs = 1f - ur; break;
            case 270: us = 1f - vr; vs = ur; break;
            case 180: us = 1f - ur; vs = 1f - vr; break;
            default: us = ur; vs = vr; break;
        }
        int cx = Math.round(us * array.width());
        int cy = Math.round(vs * array.height());
        int half = Math.min(array.width(), array.height()) / 8;
        Rect r = new Rect(Math.max(0, cx - half), Math.max(0, cy - half),
                          Math.min(array.width() - 1, cx + half), Math.min(array.height() - 1, cy + half));
        try {
            meteringRegions = new MeteringRectangle[]{new MeteringRectangle(r, 1000)};
            // In CONTINUOUS_VIDEO a trigger only locks the current lens position without scanning.
            // Use AUTO mode for the tap scan: CANCEL clears any old lock, then START performs a
            // real AF scan at the tapped AF region, and the AUTO repeating request holds the lock.
            CaptureRequest.Builder repeatBuilder = builder(CameraDevice.TEMPLATE_PREVIEW,
                    CaptureRequest.CONTROL_AF_MODE_AUTO);
            repeatBuilder.addTarget(reader.getSurface());
            CaptureRequest.Builder cancel = builder(CameraDevice.TEMPLATE_PREVIEW,
                    CaptureRequest.CONTROL_AF_MODE_AUTO);
            cancel.addTarget(reader.getSurface());
            cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
            CaptureRequest.Builder trigger = builder(CameraDevice.TEMPLATE_PREVIEW,
                    CaptureRequest.CONTROL_AF_MODE_AUTO);
            trigger.addTarget(reader.getSurface());
            trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            Log.i("iDroidCamera", "tap focus " + u + "," + v + " -> sensor " + r.toShortString() +
                  " active " + (array != null ? array.toShortString() : "null") + " orient " + sensorOrientation +
                  " front " + current.front + " zoom " + zoomRatio);
            final CaptureRequest repeat = repeatBuilder.build();
            final CaptureRequest cancelRequest = cancel.build();
            session.setRepeatingRequest(repeat, previewCallback, handler);
            session.capture(cancelRequest, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
                    logResult("tap cancel", result);
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                    Log.w("iDroidCamera", "tap cancel failed reason=" + (failure != null ? failure.getReason() : -1));
                }
            }, handler);
            session.capture(trigger.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req, long ts, long frame) {
                    Log.i("iDroidCamera", "tap trigger started frame=" + frame);
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
                    logResult("tap trigger", result);
                    lastFocusDistance = null;
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                    Log.w("iDroidCamera", "tap trigger failed reason=" + (failure != null ? failure.getReason() : -1));
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w("iDroidCamera", "tap focus failed", e);
        }
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        CaptureRequest.Builder builder = builder(template);
        builder.addTarget(target);
        return builder.build();
    }

    private void startPreview(Client client, Size[] sizes, CameraCharacteristics info) {
        try {
            OutputStream out = client.socket.getOutputStream();
            // A display mode that changed meanwhile would choose other sizes than the guest has.
            Size still = client.sentStill != null ? client.sentStill : stillSize(activity, info, sizes);
            Size preview = client.sentPreview != null ? client.sentPreview : previewSize(activity, sizes);
            if (preview == null) preview = still;
            reader = makeReader(client, out, preview, 0);
            if (!still.equals(preview))
                stillReader = makeReader(client, out, still, 1);
            try { configureSession(client); }
            catch (IllegalArgumentException e) { retryPreviewOnly(client); }
        } catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            // The camera went while it was being set up, or the guest's end failed.
            if (e instanceof CameraAccessException || e instanceof IllegalStateException) lose();
            else disconnect(client.socket);
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        final int opened = generation;
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || current != client || closed || paused) {
                    configured.close();
                    return;
                }
                session = configured;
                try {
                    ImageReader still = stillReader != null ? stillReader : reader;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (ImageReader src : new ImageReader[]{reader, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    if (client.sentPreview == null) {
                        client.socket.getOutputStream().write(dimensions.array());
                        client.sentPreview = new Size(reader.getWidth(), reader.getHeight());
                        client.sentStill = new Size(still.getWidth(), still.getHeight());
                    }
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " preview " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight() + " copy rotation " + copyRotation
                          + (zoomRatio == null ? "" : " zoom " + zoomRatio));
                    configured.setRepeatingRequest(preview, new CameraCaptureSession.CaptureCallback() {
                        private Integer lastAf, lastAe;
                        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                                 TotalCaptureResult result) {
                            Integer af = result.get(CaptureResult.CONTROL_AF_STATE);
                            Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
                            if (af != null && !af.equals(lastAf)) {
                                lastAf = af;
                                Log.i("iDroidCamera", "af state " + af + " ae " + ae);
                            }
                            if (ae != null && !ae.equals(lastAe)) {
                                lastAe = ae;
                                Log.i("iDroidCamera", "ae state " + ae + " af " + af);
                            }
                        }
                    }, handler);
                } catch (CameraAccessException | IllegalStateException e) { lose(); }
                catch (IOException e) { disconnect(client.socket); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || current != client || closed || paused) return;
                try { retryPreviewOnly(client); }
                catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client.socket); }
            }
        }, handler);
    }

    private void retryPreviewOnly(Client client) throws CameraAccessException {
        // A guest told of a larger still stream cannot take stills from the preview's.
        if (stillReader == null || (client.sentStill != null && !client.sentStill.equals(client.sentPreview))) {
            disconnect(client.socket);
            return;
        }
        stillReader.close();
        stillReader = null;
        configureSession(client);
    }

    /** Wire metadata record: kind 3, little-endian timestamp and length, then UTF-8 JSON. */
    private static byte[] metadataFrame(int kind, long timestamp, int width, int height, int rotation) {
        try {
            JSONObject metadata = new JSONObject();
            metadata.put("kind", kind).put("timestamp", timestamp)
                    .put("width", width).put("height", height).put("rotation", rotation);
            byte[] json = metadata.toString().getBytes(StandardCharsets.UTF_8);
            ByteBuffer record = ByteBuffer.allocate(13 + json.length).order(ByteOrder.LITTLE_ENDIAN);
            record.put((byte) 3).putLong(timestamp).putInt(json.length).put(json);
            return record.array();
        } catch (JSONException e) {
            return null;
        }
    }

    private ImageReader makeReader(Client client, OutputStream out, Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        byte[] frame = new byte[payload + width * height * 3 / 2];
        CameraYuv yuv = new CameraYuv(width, height, rotation);
        // The camera HAL usually hands us interleaved NV12 (U/V share storage, stride 2).
        // Bulk-copy that directly instead of re-interleaving byte by byte in Java; this is
        // the same quality, just far less CPU per frame. Other layouts/rotations fall back.
        final boolean[] direct = {false};
        frame[0] = (byte) tag;
        ByteBuffer header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        // Still captures send one image at a time, so two buffers are enough. Preview uses
        // Camera2's latest-image mode, which needs two buffers to discard stale frames. Use two
        // on low-memory devices to save one YUV buffer.
        int maxImages = tag == 1 || lowMemory(activity) ? 2 : 3;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages);
        final AtomicInteger perfSeq = new AtomicInteger();
        final AtomicInteger perfDrop = new AtomicInteger();
        final long[] lastCallbackNs = {0};
        if (diag) Log.i("iDroidCamPerf", String.format(Locale.US, "pipe tag=%d %dx%d rot=%d maxImages=%d",
                tag, width, height, rotation, maxImages));
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private boolean sending;

            @Override public void onImageAvailable(ImageReader source) {
                if (current != client || (source != reader && source != stillReader)) return;
                if (sending && tag == 1) return;
                byte[] meta = null;
                long acquiredNs = SystemClock.elapsedRealtimeNanos();
                long gapNs = lastCallbackNs[0] == 0 ? 0 : acquiredNs - lastCallbackNs[0];
                lastCallbackNs[0] = acquiredNs;
                long timestamp = 0;
                long copyNs = 0;
                boolean isDirect = false;
                try (Image image = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage()) {
                    // Always drain preview buffers, even while the guest is busy consuming the last frame.
                    if (image == null || sending) { perfDrop.incrementAndGet(); return; }
                    retries = errors = 0;
                    timestamp = image.getTimestamp();
                    header.putLong(1, timestamp);
                    Image.Plane[] planes = image.getPlanes();
                    Image.Plane y = planes[0], u = planes[1], v = planes[2];
                    if (rotation == 0) {
                        direct[0] = y.getPixelStride() == 1 && CameraYuv.isInterleavedNv12(
                                u.getBuffer(), u.getRowStride(), u.getPixelStride(),
                                v.getBuffer(), v.getRowStride(), v.getPixelStride(), width, height);
                    }
                    isDirect = direct[0];
                    long copyStart = SystemClock.elapsedRealtimeNanos();
                    if (direct[0]) {
                        yuv.copyNv12Direct(frame, payload,
                                y.getBuffer(), y.getRowStride(),
                                u.getBuffer(), u.getRowStride(),
                                v.getBuffer(), v.getRowStride());
                    } else {
                        yuv.copy(frame, payload,
                                y.getBuffer(), y.getRowStride(), y.getPixelStride(),
                                u.getBuffer(), u.getRowStride(), u.getPixelStride(),
                                v.getBuffer(), v.getRowStride(), v.getPixelStride());
                    }
                    copyNs = SystemClock.elapsedRealtimeNanos() - copyStart;
                    if (tag == 0) {
                        frame[0] = 0;
                        if (client.pendingPreviewShots > 0) {
                            frame[0] = 1;
                            client.pendingPreviewShots--;
                        }
                    }
                    meta = metadataFrame(frame[0], timestamp, width, height, rotation);
                }
                final byte[] metadata = meta;
                final long ts = timestamp, acq = acquiredNs, copy = copyNs, gap = gapNs;
                final int seq = perfSeq.incrementAndGet(), drops = perfDrop.get();
                final boolean dir = isDirect;
                final int head = frame[0];
                int luma = -1;
                if (diag && tag == 0) {
                    long sum = 0; int cnt = 0;
                    for (int i = payload; i < payload + width * height; i += 211) { sum += frame[i] & 0xff; cnt++; }
                    if (cnt > 0) luma = (int) (sum / cnt);
                }
                final int lum = luma;
                sending = true;
                sender.post(() -> {
                    long w0 = SystemClock.elapsedRealtimeNanos();
                    boolean failed = false;
                    try {
                        if (metadata != null) out.write(metadata);
                        out.write(frame);
                    } catch (IOException e) { failed = true; disconnect(client.socket); }
                    long w1 = SystemClock.elapsedRealtimeNanos();
                    if (diag) Log.i("iDroidCamPerf", String.format(Locale.US,
                            "A tag=%d n=%d drop=%d gap=%.1f age=%.1f copy=%.1f queue=%.1f write=%.1f dir=%s head=%d %dx%d ts=%d mono=%d luma=%d fail=%b",
                            tag, seq, drops, gap / 1e6, (acq - ts) / 1e6, copy / 1e6,
                            Math.max(0, (w0 - acq - copy)) / 1e6, (w1 - w0) / 1e6,
                            dir ? "direct" : "java", head, width, height, ts, w1, lum, failed));
                    handler.post(() -> {
                        sending = false;
                        if (tag == 1) onImageAvailable(source);
                    });
                });
            }
        }, handler);
        return images;
    }

    private void captureStill(Client client) {
        if (current != client || activeClient != client || session == null) { Log.i("iDroidCamera", "captureStill ignored"); return; }
        if (stillReader == null) { client.pendingPreviewShots++; Log.i("iDroidCamera", "captureStill preview fallback"); return; }
        if (stillPending) { Log.i("iDroidCamera", "captureStill already pending"); return; }
        Log.i("iDroidCamera", "captureStill start");
        // Lock focus/exposure on the preview first so the still is in focus. The trigger
        // request also keeps the repeating preview running; a timeout falls back to taking
        // the photo anyway rather than losing the shutter.
        final int opened = generation;
        stillClient = client;
        stillGeneration = opened;
        stillPending = true;
        if (stillTimeout != null) handler.removeCallbacks(stillTimeout);
        stillTimeout = () -> {
            if (!stillPending) return;
            stillPending = false;
            Log.w("iDroidCamera", "captureStill pre-capture timeout; taking still");
            takeStill(client, opened);
        };
        try {
            CaptureRequest.Builder pre = builder(CameraDevice.TEMPLATE_PREVIEW);
            pre.addTarget(reader.getSurface());
            pre.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            pre.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            pre.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            session.capture(pre.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req, long ts, long frame) {
                    Log.i("iDroidCamera", "still pre started");
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                         TotalCaptureResult result) {
                    logResult("still pre", result);
                    checkStill(result, "pre");
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req, CaptureFailure failure) {
                    Log.w("iDroidCamera", "still pre failed reason=" + (failure != null ? failure.getReason() : -1));
                }
            }, handler);
            handler.postDelayed(stillTimeout, 1300);
        } catch (CameraAccessException | IllegalStateException e) { Log.w("iDroidCamera", "captureStill failed", e); stillPending = false; takeStill(client, opened); }
    }

    private void takeStill(Client client, int expectedGeneration) {
        if (current != client || activeClient != client || session == null) { Log.i("iDroidCamera", "takeStill ignored"); return; }
        if (generation != expectedGeneration) { Log.i("iDroidCamera", "takeStill stale generation"); return; }
        if (stillReader == null) { client.pendingPreviewShots++; Log.i("iDroidCamera", "takeStill preview fallback"); return; }
        Log.i("iDroidCamera", "takeStill capture");
        try {
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface());
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req, long ts, long frame) {
                    Log.i("iDroidCamera", "takeStill started");
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    Log.w("iDroidCamera", "takeStill failed reason=" + (failure != null ? failure.getReason() : -1));
                    if (!paused && !lost) disconnect(client.socket);
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                         TotalCaptureResult result) {
                    logResult("takeStill", result);
                    Log.i("iDroidCamera", "takeStill completed");
                    // Leave the locked state so continuous AF resumes for the preview.
                    try {
                        CaptureRequest.Builder cancel = builder(CameraDevice.TEMPLATE_PREVIEW);
                        cancel.addTarget(reader.getSurface());
                        cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                        cancel.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                                CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL);
                        s.capture(cancel.build(), null, handler);
                        s.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), previewCallback, handler);
                    } catch (CameraAccessException | IllegalStateException e) { /* keep preview running */ }
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) { Log.w("iDroidCamera", "takeStill failed", e); lose(); }
    }

    /** Camera handler only. The camera is gone or was not to be had: ask again shortly, and
     *  whenever Android says it is free. */
    private void lose() {
        lost = true;
        handler.removeCallbacks(retry);
        if (retries < LIMIT) handler.postDelayed(retry, 500L << retries++);
    }

    private void recover() {
        Client client = current;
        if (lost && !paused && !closed && client != null && errors < LIMIT) open(client);
    }

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner) releaseCamera();
    }

    private void releaseCamera() {
        generation++;
        stillPending = false;
        if (stillTimeout != null) { handler.removeCallbacks(stillTimeout); stillTimeout = null; }
        activeClient = null;
        meteringRegions = null;
        activeArray = null;
        fpsRange = null;
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        releaseNow();
    }

    void resume() {
        if (!paused && !lost) return;
        paused = false;
        lost = false;
        retries = errors = 0;
        Client client = current;
        Log.i("iDroidCamera", "resumed, " + (client != null ? "iOS connected" : "no stream"));
        if (client != null) startWhenAllowed(client);
    }

    private void releaseNow() {
        if (Thread.currentThread() == thread) {
            releaseCamera();
        } else {
            CountDownLatch released = new CountDownLatch(1);
            if (handler.post(() -> {
                try { releaseCamera(); }
                finally { released.countDown(); }
            })) {
                try { released.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            closed = true;
            peer = current;
            current = null;
        }
        if (peer != null) disconnect(peer.socket);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.unregisterAvailabilityCallback(availability);
        releaseNow();
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
