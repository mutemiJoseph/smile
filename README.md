# smile

A native Android camera app that enhances the **live viewfinder** — before the shutter is
pressed — so budget Android hardware (Tecno, Infinix, Vivo Y-series, Redmi) produces photos
closer to iPhone/Galaxy rendering. What you frame is what you get.

## Why

The gap between a Tecno photo and an iPhone photo is overwhelmingly *software*. Budget
vendor camera apps ship flat tone curves, aggressive chroma noise reduction that smears
texture into watercolour, drifting white balance, and per-lens colour that doesn't match.
The sensors are usually fine.

One structural cause is worth naming: Qualcomm's multi-frame noise reduction averages frames
at **normal** exposure, so it reduces noise but buys no highlight headroom. Google's HDR+
deliberately **under**-exposes every frame, then lifts shadows from the low-noise stack.
Budget phones inherit the former. That single difference explains much of the blown-highlight
look, and it is fixable in software.

## Architecture

| Layer | Choice |
|---|---|
| Camera | CameraX 1.6.2 + `Camera2Interop` |
| Effects | `CameraEffect` + custom `SurfaceProcessor` |
| GPU | OpenGL ES 3.0 fragment shaders on `samplerExternalOES` |
| ML runtime | **none** — enhancement maths is hand-written as shaders |
| UI | Compose (BOM 2026.08.00), Material3 |
| SDK | minSdk 26, targetSdk 36, compileSdk 37 |

Two decisions carry most of the weight:

**WYSIWYG is architectural.** `CameraEffect`'s default `OUTPUT_OPTION_ONE_FOR_ALL_TARGETS`
gives the effect one output surface that CameraX copies to preview *and* capture. Preview
and saved photo cannot drift apart. (DXOMARK scores this; Samsung loses 73 vs iPhone's 93.)

**No inference runtime.** LiteIE (arXiv 2507.04277) achieves state-of-the-art low-light
enhancement with **58 parameters**. At that size it is cheaper to hand-write as a fragment
shader than to run through LiteRT — which also removes a severe risk surface, since LiteRT's
GPU backend on Mali is acknowledged-broken in several ways and many target devices ship no
usable OpenCL driver. Saves ~4 MB and runs faster.

Target download: **~4–6 MB** (arm64 split, R8 full mode). No OpenCV, no native libraries,
no dynamic feature modules — everything works offline.

## Status

Phase 1: the **Camera2 capability probe**. No public dataset exists for what Transsion /
Vivo-Y budget devices expose, so every later gate (bracketing, manual post-processing, RAW)
is decided by what real hardware reports. If the device returns `LEGACY`, only the GPU shader
path survives — which is why that path is built first and everything else is capability-gated.

## Build

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb logcat -s smile-probe
```

First connect a device with `tools/setup-device.sh` (writes udev rules; Kali ships none).

The probe also writes `camera-probe.txt` to the app's external files dir:

```bash
adb shell run-as io.giktek.smile cat files/camera-probe.txt
```

## Layout

```
art/            master renders (plate-replaced source, alpha matte)
tools/          icon generation + device setup
icon-build/     generated icon layers and mask previews
app/            the application module
```

The launcher icon is derived from a skeuomorphic TLR render. The source carried a
"Rolleiflex" nameplate, which was replaced with "smile" — the trademark had to go.
`tools/make_icons.py --preview` regenerates the assets and a mask-check sheet.
