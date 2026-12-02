package com.shivarghya.cool4k;

import android.content.Context;
import android.content.SharedPreferences;

/** User settings. Every mode records 3840 x 2160 at 30 fps; only the bitrate and codec change. */
final class Prefs {

    static final String[] QUALITY_NAMES = {"Cool", "Balanced", "High"};
    /** Video bitrate in Mbps for HEVC (H.265) and for H.264, per quality level. */
    static final int[] HEVC_MBPS = {28, 40, 55};
    static final int[] AVC_MBPS = {40, 56, 72};
    static final int AUDIO_BPS = 192_000;

    int quality = 1;           // Balanced
    boolean hevc = true;       // H.265: same picture at a lower bitrate = smaller files
    boolean eis = false;       // electronic stabilisation costs extra processing, so it starts off
    boolean dimScreen = true;  // dim the display while recording
    boolean heatGuard = true;  // watch the temperature and act before the phone overheats
    int stopTemp = 46;         // battery temperature (deg C) at which recording is stopped and saved
    boolean mic = true;
    boolean standby = true;    // close the camera after 90 s without recording or touching

    private final SharedPreferences sp;

    Prefs(Context c) {
        sp = c.getSharedPreferences("cool4k", Context.MODE_PRIVATE);
        quality = clamp(sp.getInt("quality", quality), 0, 2);
        hevc = sp.getBoolean("hevc", hevc);
        eis = sp.getBoolean("eis", eis);
        dimScreen = sp.getBoolean("dim", dimScreen);
        heatGuard = sp.getBoolean("guard", heatGuard);
        stopTemp = clamp(sp.getInt("stopTemp", stopTemp), 40, 50);
        mic = sp.getBoolean("mic", mic);
        standby = sp.getBoolean("standby", standby);
    }

    void save() {
        sp.edit()
                .putInt("quality", quality)
                .putBoolean("hevc", hevc)
                .putBoolean("eis", eis)
                .putBoolean("dim", dimScreen)
                .putBoolean("guard", heatGuard)
                .putInt("stopTemp", stopTemp)
                .putBoolean("mic", mic)
                .putBoolean("standby", standby)
                .apply();
    }

    /** True when HEVC is chosen and the phone has a hardware HEVC encoder for 4K 30. */
    boolean useHevc() {
        return hevc && CameraEngine.hevcSupported();
    }

    int videoMbps() {
        return useHevc() ? HEVC_MBPS[quality] : AVC_MBPS[quality];
    }

    int videoBps() {
        return videoMbps() * 1_000_000;
    }

    static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
