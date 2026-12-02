# Cool 4K

A private camera app for the **Oppo F31 Pro 5G**. It records video in **4K (3840 × 2160) at 30 fps only**, and it is built to keep the phone as cool as possible while it records.

## Why it runs cooler
| What it does | Why it helps |
|---|---|
| The preview on screen is a small 720p stream. Only the video file gets the 4K stream. | The camera chip doesn't have to send a second 4K picture to the screen. |
| It is locked at exactly 30 fps, and the preview runs at 30 fps too. | The camera never runs at 60 fps behind your back. |
| The screen asks for 60 Hz instead of 120 Hz, and it dims 5 s after you stop touching it. | The display is one of the biggest heat sources. |
| **Hide preview**: while you record, the preview can be switched off completely and the screen goes black. | The camera stops making the preview stream, and the screen shows nothing. Tap to peek. |
| Image processing runs in its FAST hardware modes. EIS (electronic stabilisation) is off by default, and OIS stays on. | The HIGH_QUALITY modes and EIS add extra processing on every frame. |
| HEVC (H.265) is the default format, using the hardware encoder. | You get the same picture at a lower bitrate, so files are smaller and less data is written. |
| Standby turns the camera off after 90 s without recording. | It doesn't warm up while you are just holding it. |
| SurfaceView preview, and no internet, ads, tracking or libraries. | Nothing else runs in the background. |

## Heat guard
The app watches the battery temperature, Android's thermal status and its forecast. The temperature chip at the top changes colour:
- **Warm** (from 40 °C): the screen dims.
- **Hot** (from 43 °C): the preview switches off automatically, and recording continues.
- **Too hot** (46 °C, which you can change from 42 to 50 °C): the recording is **stopped and saved** before ColorOS shuts the camera down.

## Other features
- Tap to focus and set exposure, and double-tap to go back to auto. Pinch to zoom, or tap the 1.0× chip to jump to 2×.
- The front camera also records in 4K 30 (use **Flip**).
- Long recordings are split into parts of about 3.8 GB with no gap, because of the MP4 4 GB limit.
- Videos are saved in **DCIM/Cool4K**, so they appear in Photos.
- Quality options: Cool, Balanced or High (HEVC 28 / 40 / 55 Mbps, or H.264 40 / 56 / 72 Mbps). Every option is 4K 30.

## Tips for the coolest recording
Take off the back case. Don't charge while recording. Keep the phone out of direct sun. If you don't need the network, turn on Airplane mode, or turn off 5G and hotspot.

## Build
GitHub Actions builds the APK on every push to `main`. The APK is published to the **download** branch and to Releases.
To make every update install over the old app, add the repository secret `KEYSTORE_PASS`. It unlocks `signing/release.jks.enc`.

Plain Android (Java), with no libraries.
