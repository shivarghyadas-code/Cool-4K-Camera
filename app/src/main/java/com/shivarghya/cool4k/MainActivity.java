package com.shivarghya.cool4k;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Size;
import android.view.Display;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * Cool 4K: a camera that only records 3840 x 2160 at 30 fps, built to keep the Oppo F31 Pro as cool as possible.
 * See CameraEngine for the camera side and HeatGuard for the temperature side.
 */
public class MainActivity extends Activity
        implements CameraEngine.Listener, HeatGuard.Listener, SurfaceHolder.Callback {

    private static final int REQ_PERMS = 7, REQ_MIC = 8;
    private static final long STANDBY_MS = 90_000;  // camera off after 90 s idle (not recording)
    private static final long DIM_AFTER_MS = 5_000; // dim the screen 5 s after the last touch while recording
    private static final long PEEK_MS = 6_000;      // tap the black screen to see the preview for 6 s
    private static final long MIN_FREE = 300L * 1024 * 1024;

    private static final int[] HEAT_COLORS = {0xCC15803D, 0xCCA16207, 0xCCC2410C, 0xCCB91C1C};
    private static final String[] HEAT_NAMES = {"Cool", "Warm", "Hot", "Too hot"};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Prefs prefs;
    private CameraEngine engine;
    private HeatGuard heat;

    private FrameLayout root;
    private Views.AspectSurfaceView preview;
    private Views.FocusRing ring;
    private LinearLayout blackout, standby;
    private TextView blackoutTimer, badge, tempChip, timerChip, infoChip, zoomChip, hintText;
    private TextView leftBtn, flipBtn, settingsBtn;
    private Views.RecordButton recBtn;

    private CameraEngine.Spec spec;
    private int facing = CameraCharacteristics.LENS_FACING_BACK;
    private boolean resumed, surfaceReady, pendingOpen, cameraReady, recording, inStandby, askedPerms;
    private boolean hiddenMode, previewShown = true, dimmed, heatOverride, heatWarned;
    private long recStart, lastTouch, peekUntil, lastSlowCheck;
    private int deviceDeg, heatLevel;
    private float zoom = 1f;
    private Uri lastVideo;
    private OrientationEventListener orient;
    private ScaleGestureDetector scaler;
    private GestureDetector taps;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(lp);

        prefs = new Prefs(this);
        engine = new CameraEngine(this, this);
        heat = new HeatGuard(this, this);
        buildUi();
        hideSystemBars();
        preferLowRefreshRate();

        orient = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int d) {
                if (d == ORIENTATION_UNKNOWN) return;
                deviceDeg = ((d + 45) / 90 * 90) % 360;
            }
        };
        scaler = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                setZoom(zoom * d.getScaleFactor());
                return true;
            }
        });
        taps = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                focusAt(e.getX(), e.getY());
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                engine.resetFocus();
                ring.clear();
                hint("Auto focus");
                return true;
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        hideSystemBars();
        if (!CameraEngine.hasPermission(this, Manifest.permission.CAMERA)) {
            if (!askedPerms) {
                askedPerms = true;
                requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, REQ_PERMS);
            } else {
                showPermissionHelp();
            }
            return;
        }
        startEverything();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (recording) engine.stopRecording("Recording saved because the app was closed.");
        engine.close();
        cameraReady = false;
        pendingOpen = false;
        heat.stop();
        orient.disable();
        ui.removeCallbacks(tick);
        setDim(false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        engine.release();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code != REQ_PERMS) return;
        if (CameraEngine.hasPermission(this, Manifest.permission.CAMERA)) {
            if (resumed) startEverything();
        } else {
            showPermissionHelp();
        }
    }

    private void startEverything() {
        heat.start();
        orient.enable();
        lastTouch = SystemClock.elapsedRealtime();
        ui.removeCallbacks(tick);
        ui.post(tick);
        updateInfo();
        if (!inStandby) startCamera();
    }

    private void showPermissionHelp() {
        hint("Camera permission is needed. Tap here to open the app settings.");
        hintText.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null)));
            } catch (ActivityNotFoundException ignored) {
            }
        });
    }

    // ------------------------------------------------------------------ camera

    private void startCamera() {
        if (!resumed || !CameraEngine.hasPermission(this, Manifest.permission.CAMERA)) return;
        spec = engine.select(facing);
        if (spec == null && facing != CameraCharacteristics.LENS_FACING_BACK) {
            facing = CameraCharacteristics.LENS_FACING_BACK;
            spec = engine.select(facing);
        }
        if (spec == null) {
            hint("This phone's camera does not offer 4K at 30 fps to apps.");
            return;
        }
        hintText.setOnClickListener(null);
        int other = facing == CameraCharacteristics.LENS_FACING_BACK
                ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        flipBtn.setVisibility(engine.has4k(other) ? View.VISIBLE : View.INVISIBLE);

        Size p = spec.preview;
        preview.setAspect(p.getHeight(), p.getWidth()); // the screen is portrait, the sensor is landscape
        preview.getHolder().setFixedSize(p.getWidth(), p.getHeight());
        zoom = 1f;
        zoomChip.setText("1.0×");
        zoomChip.setVisibility(spec.maxZoom > 1.01f ? View.VISIBLE : View.INVISIBLE);
        pendingOpen = true;
        tryOpen();
    }

    private void tryOpen() {
        if (!pendingOpen || !surfaceReady || spec == null) return;
        Rect f = preview.getHolder().getSurfaceFrame();
        if (f.width() != spec.preview.getWidth() || f.height() != spec.preview.getHeight()) return;
        pendingOpen = false;
        Surface s = preview.getHolder().getSurface();
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                // Tell the display this content changes 30 times a second, so it need not run at 120 Hz.
                s.setFrameRate(30f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
            } catch (Exception ignored) {
            }
        }
        engine.open(spec, s, prefs.eis);
    }

    @Override
    public void surfaceCreated(SurfaceHolder h) {
        surfaceReady = true;
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int format, int w, int hgt) {
        surfaceReady = true;
        tryOpen();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        if (cameraReady || recording) {
            if (recording) engine.stopRecording("Recording saved because the screen closed.");
            engine.close();
            cameraReady = false;
            if (resumed && !inStandby) pendingOpen = true;
        }
    }

    @Override
    public void onCameraReady(CameraEngine.Spec s) {
        cameraReady = true;
        if (!recording) hint("");
    }

    @Override
    public void onCameraError(String message) {
        cameraReady = false;
        hint(message);
    }

    @Override
    public void onRecordingStarted() {
        recording = true;
        recStart = SystemClock.elapsedRealtime();
        lastTouch = recStart;
        hiddenMode = false;
        heatWarned = false;
        peekUntil = 0;
        previewShown = true;
        recBtn.setRecording(true);
        timerChip.setVisibility(View.VISIBLE);
        timerChip.setText("● 00:00");
        leftBtn.setText("Hide preview");
        flipBtn.setEnabled(false);
        flipBtn.setAlpha(0.35f);
        settingsBtn.setEnabled(false);
        settingsBtn.setAlpha(0.35f);
        hint("");
    }

    @Override
    public void onRecordingStopped(Uri lastUri, int parts, String problem) {
        recording = false;
        heatOverride = false;
        hiddenMode = false;
        peekUntil = 0;
        previewShown = true;
        blackout.setVisibility(View.GONE);
        recBtn.setRecording(false);
        timerChip.setVisibility(View.GONE);
        leftBtn.setText("Last video");
        flipBtn.setEnabled(true);
        flipBtn.setAlpha(1f);
        settingsBtn.setEnabled(true);
        settingsBtn.setAlpha(1f);
        setDim(false);
        lastTouch = SystemClock.elapsedRealtime();
        if (lastUri != null) {
            lastVideo = lastUri;
            Toast.makeText(this, "Saved in DCIM/Cool4K" + (parts > 1 ? " (" + parts + " parts)" : ""),
                    Toast.LENGTH_SHORT).show();
        }
        if (problem != null) {
            if (resumed) {
                new AlertDialog.Builder(this).setTitle("Recording stopped").setMessage(problem)
                        .setPositiveButton("OK", null).show();
            } else {
                Toast.makeText(this, problem, Toast.LENGTH_LONG).show();
            }
        }
        updateInfo();
    }

    // ------------------------------------------------------------------ recording

    private void onRecordPressed() {
        if (recording) {
            engine.stopRecording(null);
            return;
        }
        if (!cameraReady) return;
        if (prefs.heatGuard && heatLevel >= 3) {
            new AlertDialog.Builder(this)
                    .setTitle("Phone is too hot")
                    .setMessage(heatText() + ". Recording 4K now will heat it more.\n\n"
                            + "Let it cool for a few minutes: take it out of the case, keep it in the shade, "
                            + "unplug the charger.")
                    .setPositiveButton("Wait", null)
                    .setNegativeButton("Record anyway", (d, w) -> {
                        heatOverride = true;
                        beginRecording();
                    })
                    .show();
            return;
        }
        beginRecording();
    }

    private void beginRecording() {
        if (Store.freeBytes() < MIN_FREE) {
            new AlertDialog.Builder(this).setTitle("Storage full")
                    .setMessage("Less than 300 MB is free. Delete some videos first.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        boolean audio = prefs.mic && CameraEngine.hasPermission(this, Manifest.permission.RECORD_AUDIO);
        engine.startRecording(prefs, orientationHint(), audio);
    }

    /** Which way up the video should play, from how the phone is held when recording starts. */
    private int orientationHint() {
        int s = spec == null ? 90 : spec.sensorOrientation;
        if (spec != null && spec.facing == CameraCharacteristics.LENS_FACING_FRONT) {
            return (s - deviceDeg + 360) % 360;
        }
        return (s + deviceDeg) % 360;
    }

    // ------------------------------------------------------------------ the 2-times-a-second check

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            if (recording) {
                String t = "● " + clock(now - recStart);
                timerChip.setText(t);
                blackoutTimer.setText(t);

                // Preview on/off: hidden by the user or by the heat guard, unless peeking.
                boolean show = !hiddenMode || now < peekUntil;
                if (show != previewShown) {
                    previewShown = show;
                    engine.setPreviewVisible(show);
                    blackout.setVisibility(show ? View.GONE : View.VISIBLE);
                }

                // Dim the screen a few seconds after the last touch.
                boolean idle = now - lastTouch > DIM_AFTER_MS;
                boolean wantDim = idle && (prefs.dimScreen || (prefs.heatGuard && heatLevel >= 1));
                if (wantDim != dimmed) setDim(wantDim);
            } else if (cameraReady && prefs.standby && now - lastTouch > STANDBY_MS) {
                enterStandby();
            }

            if (now - lastSlowCheck > 5_000) {
                lastSlowCheck = now;
                updateInfo();
                if (recording && Store.freeBytes() < MIN_FREE) {
                    engine.stopRecording("Storage is almost full, so the recording was stopped and saved.");
                }
            }
            ui.postDelayed(this, 500);
        }
    };

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            lastTouch = SystemClock.elapsedRealtime();
            if (dimmed) setDim(false);
        }
        return super.dispatchTouchEvent(e);
    }

    private void enterStandby() {
        inStandby = true;
        engine.close();
        cameraReady = false;
        pendingOpen = false;
        standby.setVisibility(View.VISIBLE);
    }

    private void wake() {
        inStandby = false;
        standby.setVisibility(View.GONE);
        lastTouch = SystemClock.elapsedRealtime();
        startCamera();
    }

    private void setDim(boolean on) {
        dimmed = on;
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = on ? 0.08f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    // ------------------------------------------------------------------ heat

    @Override
    public void onHeatChanged() {
        heatLevel = heat.level(prefs.stopTemp);
        tempChip.setText(heatText() + " · " + HEAT_NAMES[heatLevel] + (heat.charging ? " ⚡" : ""));
        tempChip.setBackground(Views.round(HEAT_COLORS[heatLevel], Views.dp(this, 16)));

        if (!recording || !prefs.heatGuard) return;
        if (heatLevel >= 3 && !heatOverride) {
            engine.stopRecording("The phone got too hot (" + heatText() + "), so the recording was stopped "
                    + "and saved before ColorOS shuts the camera down.\n\nLet it cool for a few minutes, "
                    + "then record again.");
        } else if (heatLevel >= 2 && !hiddenMode) {
            hiddenMode = true;
            peekUntil = 0;
            if (!heatWarned) {
                heatWarned = true;
                Toast.makeText(this, "Phone is getting hot: preview hidden to cool it down. Still recording.",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    private String heatText() {
        return Float.isNaN(heat.batteryC) ? "--°C" : String.format(Locale.US, "%.1f°C", heat.batteryC);
    }

    // ------------------------------------------------------------------ focus & zoom

    private void focusAt(float x, float y) {
        if (!cameraReady || spec == null || preview.getWidth() == 0) return;
        float dx = x / preview.getWidth(), dy = y / preview.getHeight();
        if (spec.facing == CameraCharacteristics.LENS_FACING_FRONT) dx = 1f - dx; // the selfie preview is mirrored
        float sx, sy;
        switch (spec.sensorOrientation) {
            case 0:
                sx = dx;
                sy = dy;
                break;
            case 180:
                sx = 1f - dx;
                sy = 1f - dy;
                break;
            case 270:
                sx = 1f - dy;
                sy = dx;
                break;
            default: // 90, the usual back camera
                sx = dy;
                sy = 1f - dx;
                break;
        }
        engine.focusAt(sx, sy);
        ring.show(x + preview.getLeft(), y + preview.getTop());
        hint("Focus locked · double-tap for auto");
    }

    private void setZoom(float z) {
        if (spec == null) return;
        zoom = Math.max(spec.minZoom, Math.min(spec.maxZoom, z));
        engine.setZoom(zoom);
        zoomChip.setText(String.format(Locale.US, "%.1f×", zoom));
    }

    // ------------------------------------------------------------------ info line

    private void updateInfo() {
        if (infoChip == null) return;
        int mbps = prefs.videoMbps();
        double bytesPerSec = (mbps * 1_000_000.0 + Prefs.AUDIO_BPS) / 8.0;
        long secs = (long) (Store.freeBytes() / bytesPerSec);
        String left = secs >= 3600 ? (secs / 3600) + " h " + (secs % 3600 / 60) + " min" : (secs / 60) + " min";
        infoChip.setText((prefs.useHevc() ? "HEVC" : "H.264") + " · " + mbps + " Mbps · "
                + Prefs.QUALITY_NAMES[prefs.quality] + (prefs.eis ? " · EIS" : "") + " · " + left + " left");
    }

    private void hint(String s) {
        hintText.setText(s);
        hintText.setVisibility(s == null || s.isEmpty() ? View.INVISIBLE : View.VISIBLE);
    }

    private static String clock(long ms) {
        long s = ms / 1000;
        if (s >= 3600) return String.format(Locale.US, "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60);
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    // ------------------------------------------------------------------ buttons

    private void onLeftPressed() {
        if (recording) {
            hiddenMode = !hiddenMode;
            peekUntil = 0;
            hint(hiddenMode ? "Preview hidden: the phone stays cooler. Tap the screen to peek." : "");
            leftBtn.setText(hiddenMode ? "Show preview" : "Hide preview");
            return;
        }
        Uri u = lastVideo != null ? lastVideo : Store.latest(this);
        if (u == null) {
            Toast.makeText(this, "No videos yet", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Open it in Photos: DCIM/Cool4K", Toast.LENGTH_LONG).show();
        }
    }

    private void onFlipPressed() {
        if (recording) return;
        facing = facing == CameraCharacteristics.LENS_FACING_BACK
                ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        engine.close();
        cameraReady = false;
        ring.clear();
        startCamera();
    }

    private void showSettings() {
        if (recording) return;
        int pad = Views.dp(this, 20);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, Views.dp(this, 8), pad, 0);

        box.addView(label("Quality (always 4K · 30 fps)"));
        boolean hevcOk = CameraEngine.hevcSupported();
        RadioGroup quality = new RadioGroup(this);
        String[] notes = {"smallest files, least heat", "recommended", "most detail, more heat"};
        for (int i = 0; i < 3; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(100 + i);
            rb.setText(Prefs.QUALITY_NAMES[i] + " – " + (prefs.hevc && hevcOk ? Prefs.HEVC_MBPS[i] : Prefs.AVC_MBPS[i])
                    + " Mbps (" + notes[i] + ")");
            quality.addView(rb);
        }
        quality.check(100 + prefs.quality);
        box.addView(quality);

        box.addView(label("Video format"));
        RadioGroup codec = new RadioGroup(this);
        RadioButton hevcBtn = new RadioButton(this);
        hevcBtn.setId(200);
        hevcBtn.setText(hevcOk ? "HEVC / H.265 – about 30% smaller files" : "HEVC / H.265 – not available on this phone");
        hevcBtn.setEnabled(hevcOk);
        RadioButton avcBtn = new RadioButton(this);
        avcBtn.setId(201);
        avcBtn.setText("H.264 – plays on every device and website");
        codec.addView(hevcBtn);
        codec.addView(avcBtn);
        codec.check(prefs.hevc && hevcOk ? 200 : 201);
        box.addView(codec);

        box.addView(label("Cooling"));
        Switch guard = toggle("Heat guard: hide the preview when hot, stop and save before it overheats", prefs.heatGuard);
        box.addView(guard);
        TextView limitText = new TextView(this);
        limitText.setPadding(0, Views.dp(this, 6), 0, 0);
        SeekBar limit = new SeekBar(this);
        limit.setMax(10); // 40..50 C
        limit.setProgress(prefs.stopTemp - 40);
        limitText.setText("Stop recording at battery " + prefs.stopTemp + "°C (warm from "
                + (prefs.stopTemp - 6) + "°C, hot from " + (prefs.stopTemp - 3) + "°C)");
        limit.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int v, boolean user) {
                int t = 40 + v;
                limitText.setText("Stop recording at battery " + t + "°C (warm from " + (t - 6)
                        + "°C, hot from " + (t - 3) + "°C)");
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        box.addView(limitText);
        box.addView(limit);
        Switch dim = toggle("Dim the screen while recording (5 s after you stop touching it)", prefs.dimScreen);
        box.addView(dim);
        Switch idle = toggle("Standby: switch the camera off after 90 s without recording", prefs.standby);
        box.addView(idle);
        Switch eis = toggle("Electronic stabilisation (EIS) – smoother handheld video but uses more power. "
                + "Optical stabilisation (OIS) is always on.", prefs.eis);
        box.addView(eis);
        Switch mic = toggle("Record sound", prefs.mic);
        box.addView(mic);

        TextView tips = new TextView(this);
        tips.setPadding(0, Views.dp(this, 14), 0, Views.dp(this, 8));
        tips.setTextColor(0xFF9CA3AF);
        tips.setText("For the coolest recording: take off the back case, don't charge while recording, "
                + "keep the phone out of direct sun, and turn on Airplane mode (or turn off 5G and hotspot) "
                + "if you don't need the network. Videos are saved in DCIM/Cool4K.");
        box.addView(tips);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        new AlertDialog.Builder(this)
                .setTitle("Cool 4K settings")
                .setView(scroll)
                .setPositiveButton("Save", (d, w) -> {
                    prefs.quality = Prefs.clamp(quality.getCheckedRadioButtonId() - 100, 0, 2);
                    prefs.hevc = codec.getCheckedRadioButtonId() == 200;
                    prefs.heatGuard = guard.isChecked();
                    prefs.stopTemp = 40 + limit.getProgress();
                    prefs.dimScreen = dim.isChecked();
                    prefs.standby = idle.isChecked();
                    boolean eisChanged = prefs.eis != eis.isChecked();
                    prefs.eis = eis.isChecked();
                    prefs.mic = mic.isChecked();
                    prefs.save();
                    if (eisChanged) engine.setStabilisation(prefs.eis);
                    if (prefs.mic && !CameraEngine.hasPermission(this, Manifest.permission.RECORD_AUDIO)) {
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                    }
                    updateInfo();
                    onHeatChanged();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(15);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setPadding(0, Views.dp(this, 14), 0, Views.dp(this, 4));
        return t;
    }

    private Switch toggle(String text, boolean on) {
        Switch s = new Switch(this);
        s.setText(text);
        s.setChecked(on);
        s.setPadding(0, Views.dp(this, 6), 0, Views.dp(this, 6));
        return s;
    }

    // ------------------------------------------------------------------ screen layout

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        int m = Views.dp(this, 12);

        preview = new Views.AspectSurfaceView(this);
        preview.getHolder().addCallback(this);
        preview.setOnTouchListener((v, e) -> {
            scaler.onTouchEvent(e);
            if (!scaler.isInProgress()) taps.onTouchEvent(e);
            return true;
        });
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        ring = new Views.FocusRing(this);
        root.addView(ring, new FrameLayout.LayoutParams(-1, -1));

        // Black screen shown while recording with the preview hidden.
        blackout = new LinearLayout(this);
        blackout.setOrientation(LinearLayout.VERTICAL);
        blackout.setGravity(Gravity.CENTER);
        blackout.setBackgroundColor(Color.BLACK);
        blackoutTimer = new TextView(this);
        blackoutTimer.setTextColor(0xFFE53935);
        blackoutTimer.setTextSize(28);
        blackoutTimer.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        blackout.addView(blackoutTimer);
        TextView bt = new TextView(this);
        bt.setTextColor(0xFF9CA3AF);
        bt.setGravity(Gravity.CENTER);
        bt.setPadding(m * 2, m, m * 2, 0);
        bt.setText("Still recording in 4K.\nPreview is off so the phone stays cooler.\nTap to peek for a few seconds.");
        blackout.addView(bt);
        blackout.setOnClickListener(v -> peekUntil = SystemClock.elapsedRealtime() + PEEK_MS);
        blackout.setVisibility(View.GONE);
        root.addView(blackout, new FrameLayout.LayoutParams(-1, -1));

        // Top: 4K 30 badge · timer · temperature · settings
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(m, Views.dp(this, 40), m, 0);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        badge = Views.chip(this, "4K · 30", 14);
        badge.setBackground(Views.round(0xCC0E7490, Views.dp(this, 16)));
        row.addView(badge);
        row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        timerChip = Views.chip(this, "● 00:00", 15);
        timerChip.setBackground(Views.round(0xCCB71C1C, Views.dp(this, 16)));
        timerChip.setVisibility(View.GONE);
        row.addView(timerChip);
        row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        tempChip = Views.chip(this, "--°C", 13);
        row.addView(tempChip);
        settingsBtn = Views.chip(this, "⚙", 17);
        settingsBtn.setOnClickListener(v -> showSettings());
        settingsBtn.setContentDescription("Settings");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.leftMargin = Views.dp(this, 8);
        row.addView(settingsBtn, slp);
        top.addView(row);
        infoChip = Views.chip(this, "", 12);
        infoChip.setTypeface(android.graphics.Typeface.DEFAULT);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(-2, -2);
        ilp.gravity = Gravity.CENTER_HORIZONTAL;
        ilp.topMargin = Views.dp(this, 8);
        top.addView(infoChip, ilp);
        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // Bottom: hint · zoom · [last video / hide preview] [record] [flip]
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setGravity(Gravity.CENTER_HORIZONTAL);
        bottom.setPadding(m, 0, m, Views.dp(this, 28));
        hintText = Views.chip(this, "", 13);
        hintText.setTypeface(android.graphics.Typeface.DEFAULT);
        hintText.setGravity(Gravity.CENTER);
        hintText.setVisibility(View.INVISIBLE);
        bottom.addView(hintText);
        zoomChip = Views.chip(this, "1.0×", 14);
        zoomChip.setOnClickListener(v -> setZoom(zoom < 1.95f ? 2f : 1f));
        LinearLayout.LayoutParams zlp = new LinearLayout.LayoutParams(-2, -2);
        zlp.topMargin = Views.dp(this, 10);
        zlp.bottomMargin = Views.dp(this, 14);
        bottom.addView(zoomChip, zlp);

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        leftBtn = Views.chip(this, "Last video", 13);
        leftBtn.setGravity(Gravity.CENTER);
        leftBtn.setOnClickListener(v -> onLeftPressed());
        controls.addView(leftBtn, new LinearLayout.LayoutParams(0, -2, 1f));
        recBtn = new Views.RecordButton(this);
        recBtn.setOnClickListener(v -> onRecordPressed());
        int rs = Views.dp(this, 80);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(rs, rs);
        rlp.leftMargin = rlp.rightMargin = Views.dp(this, 22);
        controls.addView(recBtn, rlp);
        flipBtn = Views.chip(this, "⟲ Flip", 13);
        flipBtn.setGravity(Gravity.CENTER);
        flipBtn.setOnClickListener(v -> onFlipPressed());
        flipBtn.setContentDescription("Switch camera");
        controls.addView(flipBtn, new LinearLayout.LayoutParams(0, -2, 1f));
        bottom.addView(controls, new LinearLayout.LayoutParams(-1, -2));
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        // Standby screen
        standby = new LinearLayout(this);
        standby.setOrientation(LinearLayout.VERTICAL);
        standby.setGravity(Gravity.CENTER);
        standby.setBackgroundColor(0xF2000000);
        TextView st = new TextView(this);
        st.setTextColor(0xFFE5E7EB);
        st.setTextSize(18);
        st.setGravity(Gravity.CENTER);
        st.setText("Camera resting to stay cool\n\nTap anywhere to start");
        standby.addView(st);
        standby.setOnClickListener(v -> wake());
        standby.setVisibility(View.GONE);
        root.addView(standby, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);
    }

    private void hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }

    /** Ask for the lowest refresh rate (60 Hz) instead of 120 Hz while this app is open: less display power. */
    @SuppressWarnings("deprecation")
    private void preferLowRefreshRate() {
        try {
            Display d = Build.VERSION.SDK_INT >= 30 ? getDisplay() : getWindowManager().getDefaultDisplay();
            if (d == null) return;
            Display.Mode cur = d.getMode(), best = null;
            for (Display.Mode mode : d.getSupportedModes()) {
                if (mode.getPhysicalWidth() != cur.getPhysicalWidth()
                        || mode.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                if (mode.getRefreshRate() < 59f) continue;
                if (best == null || mode.getRefreshRate() < best.getRefreshRate()) best = mode;
            }
            if (best != null) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.preferredDisplayModeId = best.getModeId();
                getWindow().setAttributes(lp);
            }
        } catch (Exception ignored) {
        }
    }
}
