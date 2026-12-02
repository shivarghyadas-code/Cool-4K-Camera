package com.shivarghya.cool4k;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Camera2 + hardware video encoder, set up to do as little work as possible:
 *  - the camera streams 4K only into the hardware encoder; the on-screen preview is a small 720p stream
 *  - the frame rate is locked to exactly 30 fps (preview too), never 60
 *  - noise reduction / sharpening run in their FAST hardware modes, not the slow HIGH_QUALITY ones
 *  - electronic stabilisation (EIS) is off unless switched on; optical stabilisation (OIS) stays on
 *  - while recording, the preview stream can be switched off completely (screen shows black)
 *  - one capture session is reused for preview and recording (a "persistent" encoder surface),
 *    so starting a recording does not restart the camera
 * Everything runs on one background thread, in order.
 */
@SuppressLint("MissingPermission")
final class CameraEngine {

    static final int W = 3840, H = 2160, FPS = 30;
    /** Keep each file under 4 GB (the MP4 limit). The next part starts with no gap. */
    private static final long SPLIT_BYTES = 3_800_000_000L;
    private static final String TAG = "Cool4K";

    interface Listener {
        void onCameraReady(Spec spec);

        void onCameraError(String message);

        void onRecordingStarted();

        /** lastUri: newest saved file (or null); parts: how many files were saved; problem: why it stopped, or null. */
        void onRecordingStopped(Uri lastUri, int parts, String problem);
    }

    /** What the chosen camera can do. */
    static final class Spec {
        String id;
        int facing;
        int sensorOrientation;
        Size preview;
        Range<Integer> fps;
        Rect active;
        boolean hasEis, hasOis, hasAfAuto, hasAfVideo;
        int maxAfRegions, maxAeRegions;
        float minZoom = 1f, maxZoom = 1f;
        boolean zoomRatioApi;
        int[] nrModes, edgeModes, aberrationModes, hotPixelModes;
    }

    private final Context ctx;
    private final Listener listener;
    private final CameraManager mgr;
    private final HandlerThread thread;
    private final Handler bg;
    private final Handler main = new Handler(Looper.getMainLooper());

    // --- only touched on the background thread ---
    private int generation;
    private Spec spec;
    private Surface previewSurface;
    private Surface recorderSurface;     // persistent encoder input surface, reused for every recording
    private CameraDevice device;
    private CameraCaptureSession session;
    private MediaRecorder recorder;
    private boolean recording, previewOn = true, limitHit;
    private boolean eis;
    private float zoom = 1f;
    private MeteringRectangle[] regions;
    private boolean focusLocked;
    private String stamp;
    private int part;
    private Store.Item current, next;
    private final List<Uri> finished = new ArrayList<>();

    private static Boolean hevcOk;

    CameraEngine(Context c, Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
        mgr = (CameraManager) c.getSystemService(Context.CAMERA_SERVICE);
        thread = new HandlerThread("camera");
        thread.start();
        bg = new Handler(thread.getLooper());
    }

    // ---------------------------------------------------------------- choosing a camera (main thread)

    /** First camera facing that way that can record 3840x2160 at 30 fps, or null. */
    Spec select(int facing) {
        try {
            for (String id : mgr.getCameraIdList()) {
                CameraCharacteristics c = mgr.getCameraCharacteristics(id);
                Integer f = c.get(CameraCharacteristics.LENS_FACING);
                if (f == null || f != facing) continue;
                StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null || !supports4k30(map)) continue;
                return describe(id, facing, c, map);
            }
        } catch (Exception e) {
            Log.w(TAG, "select", e);
        }
        return null;
    }

    boolean has4k(int facing) {
        return select(facing) != null;
    }

    private static boolean supports4k30(StreamConfigurationMap map) {
        Size[] sizes = map.getOutputSizes(MediaRecorder.class);
        if (sizes == null) return false;
        for (Size s : sizes) {
            if (s.getWidth() == W && s.getHeight() == H) {
                long d = map.getOutputMinFrameDuration(MediaRecorder.class, s);
                return d <= 33_400_000L; // one frame every 33.3 ms = 30 fps
            }
        }
        return false;
    }

    private static Spec describe(String id, int facing, CameraCharacteristics c, StreamConfigurationMap map) {
        Spec s = new Spec();
        s.id = id;
        s.facing = facing;
        Integer so = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
        s.sensorOrientation = so == null ? 90 : so;
        s.preview = pickPreview(map.getOutputSizes(SurfaceHolder.class));
        s.fps = pickFps(c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
        Rect a = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        s.active = a != null ? a : new Rect(0, 0, 4000, 3000);

        s.hasEis = contains(c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        s.hasOis = contains(c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        int[] af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        s.hasAfVideo = contains(af, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        s.hasAfAuto = contains(af, CaptureRequest.CONTROL_AF_MODE_AUTO);
        Integer maxAf = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Integer maxAe = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        s.maxAfRegions = maxAf == null ? 0 : maxAf;
        s.maxAeRegions = maxAe == null ? 0 : maxAe;

        s.nrModes = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
        s.edgeModes = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES);
        s.aberrationModes = c.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES);
        s.hotPixelModes = c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES);

        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> zr = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (zr != null) {
                s.zoomRatioApi = true;
                s.minZoom = Math.max(zr.getLower(), 0.5f);
                s.maxZoom = Math.min(zr.getUpper(), 10f);
            }
        }
        if (!s.zoomRatioApi) {
            Float mz = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            s.maxZoom = mz == null ? 1f : Math.min(mz, 10f);
        }
        return s;
    }

    /** A small 16:9 preview (720p) - the screen does not need 4K, and a smaller stream means less work. */
    private static Size pickPreview(Size[] sizes) {
        Size best = null;
        if (sizes != null) {
            for (Size s : sizes) {
                if (s.getWidth() * 9 != s.getHeight() * 16) continue;
                if (s.getWidth() > 1280) continue;
                if (best == null || s.getWidth() > best.getWidth()) best = s;
            }
        }
        return best != null ? best : new Size(1280, 720);
    }

    /** Exactly 30-30 if offered, so the camera never runs faster than it records. */
    private static Range<Integer> pickFps(Range<Integer>[] ranges) {
        Range<Integer> best = null;
        if (ranges != null) {
            for (Range<Integer> r : ranges) {
                if (r.getLower() == FPS && r.getUpper() == FPS) return r;
                if (r.getUpper() == FPS && (best == null || r.getLower() > best.getLower())) best = r;
            }
        }
        return best != null ? best : new Range<>(FPS, FPS);
    }

    private static boolean contains(int[] arr, int v) {
        if (arr == null) return false;
        for (int a : arr) if (a == v) return true;
        return false;
    }

    /** True if the phone has a hardware-friendly HEVC (H.265) encoder for 4K 30. */
    static synchronized boolean hevcSupported() {
        if (hevcOk != null) return hevcOk;
        boolean ok = false;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder()) continue;
                if (Build.VERSION.SDK_INT >= 29 && info.isSoftwareOnly()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_HEVC)) continue;
                    MediaCodecInfo.VideoCapabilities vc = info.getCapabilitiesForType(type).getVideoCapabilities();
                    if (vc != null && vc.areSizeAndRateSupported(W, H, FPS)) ok = true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "hevc check", e);
        }
        hevcOk = ok;
        return ok;
    }

    // ---------------------------------------------------------------- opening / closing

    void open(Spec s, Surface preview, boolean stabilisation) {
        bg.post(() -> {
            closeInternal(null);
            final int gen = ++generation;
            spec = s;
            previewSurface = preview;
            eis = stabilisation;
            zoom = 1f;
            regions = null;
            focusLocked = false;
            try {
                ensureRecorderSurface();
                mgr.openCamera(s.id, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice d) {
                        if (gen != generation) {
                            d.close();
                            return;
                        }
                        device = d;
                        createSession(gen);
                    }

                    @Override
                    public void onDisconnected(CameraDevice d) {
                        if (gen == generation) lost("The camera was taken by another app.");
                        d.close();
                    }

                    @Override
                    public void onError(CameraDevice d, int error) {
                        if (gen == generation) lost(error == ERROR_CAMERA_DISABLED
                                ? "The phone blocked the camera (it may be too hot). Let it cool down."
                                : "Camera error (" + error + "). Close and reopen the app.");
                        d.close();
                    }
                }, bg);
            } catch (Exception e) {
                Log.w(TAG, "open", e);
                post(() -> listener.onCameraError("Could not open the camera: " + e.getMessage()));
            }
        });
    }

    private void lost(String why) {
        stopInternal(why);
        closeInternal(null);
        post(() -> listener.onCameraError(why));
    }

    /**
     * Creates the reusable encoder surface once. A throw-away recorder is prepared with it,
     * which tells the surface its 4K size before the camera session is built.
     */
    private void ensureRecorderSurface() throws Exception {
        if (recorderSurface != null) return;
        recorderSurface = MediaCodec.createPersistentInputSurface();
        File tmp = new File(ctx.getCacheDir(), "warmup.mp4");
        MediaRecorder r = newRecorder();
        try {
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setVideoEncoder(hevcSupported() ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
            r.setVideoSize(W, H);
            r.setVideoFrameRate(FPS);
            r.setVideoEncodingBitRate(40_000_000);
            r.setInputSurface(recorderSurface);
            r.setOutputFile(tmp.getAbsolutePath());
            r.prepare();
        } finally {
            r.release();
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private MediaRecorder newRecorder() {
        return Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(ctx) : new MediaRecorder();
    }

    @SuppressWarnings("deprecation")
    private void createSession(int gen) {
        try {
            device.createCaptureSession(Arrays.asList(previewSurface, recorderSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            if (gen != generation) {
                                s.close();
                                return;
                            }
                            session = s;
                            applyRepeating();
                            final Spec sp = spec;
                            post(() -> listener.onCameraReady(sp));
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            if (gen == generation)
                                post(() -> listener.onCameraError("This camera could not start 4K recording."));
                        }
                    }, bg);
        } catch (Exception e) {
            Log.w(TAG, "session", e);
            post(() -> listener.onCameraError("Could not start the camera: " + e.getMessage()));
        }
    }

    void close() {
        bg.post(() -> closeInternal("Recording saved (camera closed)."));
    }

    private void closeInternal(String reasonIfRecording) {
        if (recording) stopInternal(reasonIfRecording);
        generation++;
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
            }
            session = null;
        }
        if (device != null) {
            try {
                device.close();
            } catch (Exception ignored) {
            }
            device = null;
        }
    }

    void release() {
        bg.post(() -> {
            closeInternal("Recording saved (app closed).");
            if (recorderSurface != null) {
                recorderSurface.release();
                recorderSurface = null;
            }
            thread.quitSafely();
        });
    }

    // ---------------------------------------------------------------- capture settings

    private CaptureRequest.Builder base() throws CameraAccessException {
        CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        Spec s = spec;
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, s.fps);

        if (focusLocked && s.hasAfAuto) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        } else if (s.hasAfVideo) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }
        if (regions != null) {
            if (s.maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
            if (s.maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
        }

        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, eis && s.hasEis
                ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        if (s.hasOis) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        }
        // Light-weight image processing: FAST modes run in real time on the ISP; HIGH_QUALITY ones cost more power.
        setIf(b, CaptureRequest.NOISE_REDUCTION_MODE, s.nrModes, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
        setIf(b, CaptureRequest.EDGE_MODE, s.edgeModes, CaptureRequest.EDGE_MODE_FAST);
        setIf(b, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, s.aberrationModes,
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST);
        setIf(b, CaptureRequest.HOT_PIXEL_MODE, s.hotPixelModes, CaptureRequest.HOT_PIXEL_MODE_FAST);

        if (s.zoomRatioApi && Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        } else if (zoom > 1.01f) {
            Rect a = s.active;
            int cw = (int) (a.width() / zoom), ch = (int) (a.height() / zoom);
            int cx = a.width() / 2, cy = a.height() / 2;
            b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(cx - cw / 2, cy - ch / 2, cx + cw / 2, cy + ch / 2));
        }
        return b;
    }

    private static void setIf(CaptureRequest.Builder b, CaptureRequest.Key<Integer> key, int[] modes, int value) {
        if (contains(modes, value)) b.set(key, value);
    }

    /** Sends the current settings. The preview stream is left out while recording with the preview hidden. */
    private void applyRepeating() {
        if (session == null || device == null) return;
        try {
            CaptureRequest.Builder b = base();
            boolean showPreview = previewOn || !recording;
            if (showPreview) b.addTarget(previewSurface);
            if (recording) b.addTarget(recorderSurface);
            session.setRepeatingRequest(b.build(), null, bg);
        } catch (Exception e) {
            Log.w(TAG, "repeating", e);
        }
    }

    private final Runnable applyRunnable = this::applyRepeating;

    void setZoom(float z) {
        bg.post(() -> {
            if (spec == null) return;
            zoom = Math.max(spec.minZoom, Math.min(spec.maxZoom, z));
            bg.removeCallbacks(applyRunnable);
            bg.post(applyRunnable);
        });
    }

    void setStabilisation(boolean on) {
        bg.post(() -> {
            eis = on;
            applyRepeating();
        });
    }

    void setPreviewVisible(boolean on) {
        bg.post(() -> {
            if (previewOn == on) return;
            previewOn = on;
            applyRepeating();
        });
    }

    /** Focus and exposure on a point. x, y are 0..1 in the sensor's own (landscape) coordinates. */
    void focusAt(float x, float y) {
        bg.post(() -> {
            if (session == null || spec == null) return;
            int w = spec.active.width(), h = spec.active.height();
            int half = (int) (Math.min(w, h) * 0.08f);
            int cx = (int) (x * w), cy = (int) (y * h);
            Rect r = new Rect(clamp(cx - half, 0, w - 2), clamp(cy - half, 0, h - 2),
                    clamp(cx + half, 1, w - 1), clamp(cy + half, 1, h - 1));
            regions = new MeteringRectangle[]{new MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1)};
            focusLocked = spec.hasAfAuto && spec.maxAfRegions > 0;
            applyRepeating();
            if (focusLocked) {
                try {
                    CaptureRequest.Builder b = base();
                    if (previewOn || !recording) b.addTarget(previewSurface);
                    if (recording) b.addTarget(recorderSurface);
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                    session.capture(b.build(), null, bg);
                } catch (Exception e) {
                    Log.w(TAG, "focus", e);
                }
            }
        });
    }

    void resetFocus() {
        bg.post(() -> {
            regions = null;
            focusLocked = false;
            applyRepeating();
        });
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---------------------------------------------------------------- recording

    void startRecording(Prefs p, int orientationHint, boolean withAudio) {
        final boolean hevc = p.useHevc();
        final int bitrate = p.videoBps();
        bg.post(() -> {
            if (recording || session == null) return;
            finished.clear();
            limitHit = false;
            stamp = Store.stamp();
            part = 1;
            try {
                current = Store.create(ctx, stamp, part);
                MediaRecorder r = newRecorder();
                recorder = r;
                if (withAudio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
                r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                r.setOrientationHint(orientationHint);
                r.setVideoEncoder(hevc ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
                r.setVideoSize(W, H);
                r.setVideoFrameRate(FPS);
                r.setVideoEncodingBitRate(bitrate);
                if (withAudio) {
                    r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                    r.setAudioSamplingRate(48_000);
                    r.setAudioChannels(2);
                    r.setAudioEncodingBitRate(Prefs.AUDIO_BPS);
                }
                r.setInputSurface(recorderSurface);
                r.setOutputFile(current.pfd.getFileDescriptor());
                r.setMaxFileSize(SPLIT_BYTES);
                r.setOnInfoListener(this::onInfo);
                r.setOnErrorListener((mr, what, extra) -> stopInternal("The video encoder stopped (error " + what + "). The video so far was saved."));
                r.prepare();

                recording = true;
                previewOn = true;
                applyRepeating();
                r.start();
                post(listener::onRecordingStarted);
            } catch (Exception e) {
                Log.w(TAG, "start", e);
                recording = false;
                if (recorder != null) {
                    try {
                        recorder.reset();
                    } catch (Exception ignored) {
                    }
                    recorder.release();
                    recorder = null;
                }
                Store.discard(ctx, current);
                current = null;
                applyRepeating();
                post(() -> listener.onRecordingStopped(null, 0, "Could not start recording: " + e.getMessage()));
            }
        });
    }

    /** Handles the 4 GB file limit: the next part is started seamlessly. */
    private void onInfo(MediaRecorder mr, int what, int extra) {
        if (mr != recorder) return;
        if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING) {
            try {
                next = Store.create(ctx, stamp, part + 1);
                mr.setNextOutputFile(next.pfd.getFileDescriptor());
            } catch (Exception e) {
                Log.w(TAG, "next file", e);
                Store.discard(ctx, next);
                next = null;
            }
        } else if (what == MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED) {
            if (next != null) {
                Store.publish(ctx, current);
                finished.add(current.uri);
                current = next;
                next = null;
                part++;
            }
        } else if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
                || what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
            limitHit = true;
            stopInternal(null);
        }
    }

    void stopRecording(String reason) {
        bg.post(() -> stopInternal(reason));
    }

    private void stopInternal(String reason) {
        if (!recording) return;
        recording = false;
        boolean ok = true;
        try {
            recorder.stop();
        } catch (RuntimeException e) {
            ok = limitHit; // stop() throws when nothing was recorded (e.g. stopped within a second)
        }
        try {
            recorder.reset();
        } catch (Exception ignored) {
        }
        recorder.release();
        recorder = null;
        if (next != null) {
            Store.discard(ctx, next);
            next = null;
        }
        Uri last = finished.isEmpty() ? null : finished.get(finished.size() - 1);
        int parts = finished.size();
        if (ok) {
            Store.publish(ctx, current);
            last = current.uri;
            parts++;
        } else {
            Store.discard(ctx, current);
        }
        current = null;
        previewOn = true;
        applyRepeating();
        final Uri fLast = last;
        final int fParts = parts;
        final String why = reason != null ? reason : (ok ? null : "The video was too short to save.");
        post(() -> listener.onRecordingStopped(fLast, fParts, why));
    }

    private void post(Runnable r) {
        main.post(r);
    }

    static boolean hasPermission(Context c, String perm) {
        return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }
}
