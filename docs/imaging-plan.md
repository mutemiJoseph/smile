# smile — iPhone-grade imaging: requirements and plan

_Drafted 2026-10-26. Device under test: TECNO KM5 (MT6768, 13 MP, single rear lens, Camera2 FULL)._

## 1. Expected outcome

A photo from smile on the KM5 should be hard to tell apart from an iPhone 13 Pro Max shot of the
same scene at normal viewing size (phone screen, Instagram). At 100% crop it should look **clean
and smooth**, not grainy, blotchy or crunchy. The colour should be **natural**, not vivid. The
zoom and preset arch should feel like the iOS wheel: it follows the finger, flings, settles into
detents and never stutters.

What we cannot promise: optical-telephoto quality at 2x and above. The KM5 has one 13 MP lens,
and the iPhone has a 3x telephoto. The goal for zoom is "clearly better than the stock Tecno
camera's zoom, and never mush".

## 2. What is wrong today (measured)

| Symptom you reported | Measured cause |
|---|---|
| Pixelating, blocky | Main shader is `precision mediump` (fp16 on Mali). fp16 cannot address single pixels in a 4064-px still, so neighbouring pixels share texels and every 1-px sampling offset (NR, sharpening) lands on the wrong texel. |
| Grainy, not smooth | Vendor NR is switched off, and our replacement is a 3×3 luma filter. Then +1.5 EV of auto-lift, clarity and sharpening amplify the grain. At matched scale our high-frequency energy is **~3× the iPhone's** (125 vs 40), and most of that is noise. |
| "Too saturated" | Mostly *colour noise*: red/blue blotches on edges at 100% (chroma is denoised at 1/4 res and upsampled bilinearly, so it bleeds across edges). Also, the tone curve runs **per RGB channel**, which pushes saturation and shifts hue (wood goes orange). Vibrance 1.18 adds more on top. |
| Too sharp in places | Three sharpeners stack: vendor EDGE (still on), our clarity, and our fine sharpen. |
| Too bright indoors | Auto-lift aims every scene at the same key. Indoor median is 137, against the iPhone's 118. The iPhone keeps dim scenes dim and night scenes dark (night sample: median 35). |
| Zoom is super blurry | CameraX zoom = the ISP crops and **upscales** to 12 MP. Our NR and sharpening then run on interpolated pixels and make mush. The 1280×960 preview is also digitally zoomed, so the viewfinder looks worse still. |
| Arch feels stuck | Every drag event recomposes the whole camera screen, re-measures every label's text and calls `setZoomRatio`, so it janks on this GPU. There is no fling or inertia. Pill drags and wheel drags use different speed mappings. |
| Centre line | The yellow apex tick under the pointer. To be removed. |

## 3. Requirements (acceptance criteria)

Each criterion is checked on a fixed scene set (§5), against an iPhone shot of the same scene where we have one.

**Tone**
- T1. Median luma: daylight 115–135, indoor 100–125, night 25–60 (night stays night).
- T2. p1 ≤ 10 (real blacks). Clipping ≤ 1% outside light sources.
- T3. No halos at high-contrast edges (overshoot ≤ 5%).

**Colour**
- C1. Mean saturation within ±10% of the iPhone shot of the same scene. No colour noise visible at 100%.
- C2. Hue preserved through tone mapping: skin and wood hue drift ≤ 5°.
- C3. Neutral grey reads neutral (R/B within 3%). The warm bias is mild and matches the iPhone (R/B ≈ 1.10–1.13 indoors).

**Detail / noise**
- D1. Flat-region noise at 100% ≤ 1.3× the iPhone's. High-frequency energy within 0.8–1.3× of the iPhone at matched scale.
- D2. No blocking or pixelation at 100%. No double sharpening.
- D3. Edges crisp, texture kept (no watercolour).

**Zoom**
- Z1. At 2x, sharper and cleaner than the stock Tecno camera at 2x on the same scene.
- Z2. The viewfinder stays sharp while zoomed.

**Controls**
- U1. Accent colour is iOS yellow `#FFD60A` everywhere.
- U2. The arch holds 60 fps during drag and fling (`dumpsys gfxinfo`: janky frames < 5%).
- U3. The wheel follows the finger 1:1, has fling and decay, snaps magnetically to labelled stops with a haptic tick, and has no centre line.
- U4. A drag that starts on the pills carries over into the wheel without a jump.

**Performance**
- P1. Shutter to saved photo ≤ 2.0 s with burst merge. Preview ≥ 28 fps.

## 4. Plan (in build order)

### Phase 0 — Measurement rig (so "better" is a number, not a feeling)
- Move the numpy pipeline port and metrics into `tools/sim/` (`sim.py`, `metrics.py`).
  - New metrics: flat-patch noise, chroma noise, edge overshoot, hue drift, high-frequency energy ratio.
- `tools/abshoot.sh`: one command that captures smile and the stock camera back to back over adb, pulls both, and writes a comparison sheet and a metrics table.
- Scene set:
  1. Indoor desk (your reference).
  2. Backlit window.
  3. Outdoor daylight.
  4. Night street.
  5. 2x zoom on text.
- **Needs you once:** shoot the same five scenes on the iPhone from the same spot as the KM5. Your existing Oct 19 pair counts for scene 1.

### Phase 1 — Correctness (fast, big win)
- `precision highp` in `SmileShader` (preview and still).
- Disable vendor EDGE as well as NR (the HAL honours `EDGE_MODE_OFF`, per `probe/tecno-km5-verified.txt`).
- `ImageCapture.setJpegQuality(100)` so the vendor JPEG adds no blocking before we re-encode.
- Edge-aware chroma upsampling (joint bilateral, guided by full-res luma). This removes the colour bleed and blotches.

### Phase 2 — Smoothness: multi-frame merge (what actually makes iPhone photos clean)
- Capture a burst of 4–6 frames at the same exposure (`BURST_CAPTURE` and per-frame control are confirmed on the KM5).
- Align them with the existing `FrameAlign`.
- Merge robustly, rejecting moving pixels, then run the look on the merged frame. Noise drops by about √N; that is HDR+ / Deep Fusion's core idea.
- Reuse `BracketCapture` / `ExposureFusion` plumbing; the existing bracket path stays for high-contrast scenes.
- Fallback when a burst is impossible: vendor NR HIGH_QUALITY above ISO ~800.

### Phase 3 — Tone and colour like Apple
- Tone-map **luminance**, then scale RGB by the ratio (hue-preserving), with gentle chroma roll-off in highlights.
- Vibrance down to about 1.05. Saturation then comes from clean colour, not noise.
- Scene-adaptive key from absolute brightness (EV100 from exposure × ISO): daylight gets a normal key, indoor a little lift, night stays dark.
- Re-tune presets on top of the new baseline.

### Phase 4 — One sharpener, done once
- Remove the stacked sharpening.
- A single halo-limited sharpen at output resolution, scaled by the post-merge noise level.
- Clarity stays mid-frequency only and is noise-gated.

### Phase 5 — Zoom
- Capture at full sensor resolution, crop ourselves, burst-merge the crop, and upscale with a Lanczos plus edge-aware sharpen. Never let the ISP upscale and then process mush.
- Raise the preview stream resolution while zoomed beyond 1.5x.
- Stretch goal: multi-frame super-resolution from hand-shake (Google's Super Res Zoom approach).

### Phase 6 — Arch controls
- Accent becomes iOS yellow `#FFD60A` (`Smile.Champagne` is replaced app-wide).
- Draw the wheel's ticks and labels once into a layer and rotate it with `graphicsLayer { rotationZ }` around the disc centre. Cache the text layouts. The readout stays static at the apex.
- Zoom state is read only inside the dial, so drags stop recomposing the camera screen.
- `VelocityTracker`, then `animateDecay` and magnetic snapping to labelled stops. Rubber-band at the range ends.
- One gesture handler shared by the pills and the wheel. Throttle `setZoomRatio` to the display frame rate.
- Remove the centre tick.

**Order of work:** Phase 0 → 1 + 6 together (quick and visible) → 3 → 2 → 4 → 5. Each phase ends with an A/B sheet and a metrics table against §3. A phase is only "done" when its criteria pass.

## 5. Verification
- `tools/abshoot.sh <scene>`, then metrics against §3 and a side-by-side sheet with the iPhone reference.
- 100% crops reviewed for every phase (the grain and colour-noise issues only show there).
- `adb shell dumpsys gfxinfo io.giktek.smile` during a dial drag for U2.
- `quality-log.txt` for preview tier and render time; shutter-to-save from the status line for P1.

## 6. Progress log

**2026-10-26 — Phase 0, Phase 1, Phase 6 done** (desk/floor scene, A/B vs stock)

| metric | smile before | smile after Phase 1 | stock |
|---|---|---|---|
| luma noise (noiseY) | 21.0 | 6.6 | 6.6 |
| colour noise (noiseC) | 4.9 | 1.8 | 1.8 |
| halo | 0.19 | 0.13 | 0.15 |
| blocking | 1.00 | 0.98 | 0.99 |
| saturation | — | 0.43 | 0.37 → still high: Phase 3 |

- Rig: `tools/abshoot.sh <scene> [iphone.jpg]` → `probe/ab/<scene>/` (sheet + metrics).
  The numpy port is in `tools/sim/sim.py`.
- Phase 1: shader `highp`; vendor EDGE off; HAL JPEG quality 100; luma-guided chroma blur
  and joint-bilateral upsample; vendor NR switched by ISO (OFF < 160, HQ > 250), with our
  luma NR backing off while it is on.
- Phase 6: wheel drawn once and rotated as a layer; drag with no touch slop; fling and
  magnetic snap; rubber-band ends; pills and wheel share one state; iOS yellow; apex tick
  and spirit-level line removed. `gfxinfo` during drag and fling: 3.6% janky frames.
- Open: at 100% smile is now slightly softer than stock (vendor sharpening off, ours
  conservative) → Phase 4. Hue and saturation → Phase 3. Still waiting on iPhone shots of
  the five scenes.

**2026-10-28 — v3/v4 look, night mode, full camera UI**

- Colour: tone is mapped on luminance and colour scaled in display space (hue and
  saturation exact; per-channel curves had inflated shadow chroma 3–5× the iPhone's).
  The exposure target follows scene EV100, so night stays dark (iPhone night median ~25).
- The "yellow" shade (user's reference pair): neutrals at R/B 1.04 and hue 62° on the
  iPhone vs 0.96 on the Tecno, and a sunlit wall held at saturation 0.36 vs 0.11. It is
  sun warmth kept, plus a yellow lean (blue pulled down) → BASELINE gains B 0.91,
  asymmetric WB (warm casts 30% corrected, cool fully), highlights keep colour.
- Night: 4–6 frame burst, 6-level sub-pixel alignment, robust GPU merge
  (−36% fine noise before the alignment upgrade).
- Zoom: per-frame GPU compensation from each request's CONTROL_ZOOM_RATIO.
- UI: top bar, tools tray (flash/night/exposure/timer/aspect/styles), rangefinder focus
  ring with a tappable sun and live EV scale, AE/AF lock, grid, level, settings screen,
  volume-key shutter, Night/Photo/Video/Pro modes, Pro wheels (ISO/S/WB/focus/EV).
- Filters: Natural, Vivid, Golden, Cinematic (teal & orange), Vintage (faded film),
  Cool, Noir (red-filter deep contrast), Mono (classic B&W).
- Perf: test the release build. The debug build runs Compose interpreted (69 ms per UI
  frame); release measures 1.2% janky frames, median 16 ms. Release APK is 2.1 MB.
- Open: filters and the new rendering still need a still-scene A/B (the phone was being
  handled), and the night merge needs re-measuring after the alignment upgrade.

**2026-10-29 — test pass and fixes**
- Skin "burn": colour now grows as scale^0.55 when tone lifts a pixel, a soft knee
  replaces channel clipping, and a narrow skin hue nudge was added. Hand shot: skin
  saturation 0.42 → 0.32, R-channel clipping 5.8% → 1.6%.
- Gallery chip opens the exact capture (REVIEW intent) and loads the newest smile photo
  at launch.
- Instant capture: the thumbnail comes from the processed preview frame at once; the
  shutter frees when the sensor is done; decode, rotate, crop and encode run off the UI
  and GL threads.
- Video was 640×480: a 12 MP still stream next to video forced the HAL to downgrade.
  Per-mode binding → 1080×1920 at ~20 Mbps.
- Night: alignment runs behind capture, with the reference pyramid cached. File arrives
  8.4 s → 6.4 s; −57% flat-area noise, no ghosting. Progress ring and "Hold still" hint.
- From Halide: live histogram and focus peaking (viewfinder only) in Pro; film grain on
  Vintage, Noir and Mono.
- Lock: no duplicate toast; the ring fades while the AE/AF LOCK badge stays.
- Open: sky colour (needs outdoor testing). The iPhone keeps sky saturation at 0.32;
  the Tecno HAL's input is already ~0.09.

**2026-10-30 — automatic night rendering, viewfinder freeze**
- Freeze: an EGL window surface destroyed while current is only marked for deletion,
  so the next eglCreateWindowSurface on the reused viewfinder window failed with
  EGL_BAD_ALLOC (0x3003) after every rebind (lens flip, mode or settings change). Fix:
  switch to the pbuffer before destroying, plus retry. A surface event log goes to
  files/gl-events.txt.
- Night in Photo mode (no switch): nightness = EV ramp (5→1.5) × dark-share ramp
  (0.15→0.45), so lit rooms at EV 3–4 are unaffected. Lift cap 1.4→0.8 EV; black point
  from p3; LTM shadow lift −85% (the "glow" around lights); clarity −70%; sharpen −60%;
  longer shoulder. Sim on the dusk shot: sky 92→62/255, dark noise 0.017→0.006,
  p99 217 (Samsung samples 190–218). Auto multi-frame from EV < 4.5 when the frame is
  >25% dark.

**2026-12-21 — every photo is a merged burst; deeper, crisper look**
- Research (Deep Fusion / Photonic Engine, DXOMARK on iPhone 17 Pro and 18 Pro): the iPhone
  merges several frames for *every* photo in normal light, not only at night; its rendering
  is bright with real blacks, rich but natural colour, high texture with restrained sharpening.
- Photo mode now shoots a short burst (3 frames below ISO 300, 4 to ISO 800, 5 above),
  aligned and robustly merged with the night pipeline, then rendered with noise gates scaled
  by 1/sqrt(N). Flash, Pro and video keep single frames. Settings → Detail fusion turns it off.
  JPEG decoding moved out of the capture callback, so the next frame is requested at once.
- Look: contrast 1.26 → 1.38, local shadow lift 0.45 → 0.28 (p1 10-14 → 3-5, no more milky
  blacks), clarity 0.20 → 0.26, new mid-band "definition" (1-2.5 px band-pass, noise-gated,
  halo-clamped), new skin-protected vibrance, 1-LSB triangular dither against banding.
- Bug: ChromaDenoise returned the horizontal blur pass only; colour noise is now blurred in
  both directions (noiseC −7% single frame).
- tools/rig: runs the app's real GLSL on Mesa llvmpipe against KM5 frames, with a synthetic
  handheld burst merged by BurstMerge's own shaders. On v3-floor / arm (4 frames): luma noise
  24.7 → 22.5 and 18.0 → 14.0, colour noise −20-30%, p1 10 → 3.7 and 5.4 → 1.1.
- Not yet verified on the KM5: burst timing (hold-still window) and the merge on real
  handheld motion. Re-measure P1 (shutter to saved) with the release build.

**2026-12-21 (pass 2) — after the first device test: "far from what I want"**
- Device shot (bedroom, indoor) vs the stock camera and an iPhone-17-style rendering of the
  same frame: Smile's photo was soft (merge blur), grainy, cream-yellow (walls R/B 1.32,
  G/B 1.17 vs 1.20 / 1.11), with dark clothing crushed to 0/255 and dull highlights (p99 212).
- Merge: frames are captured as JPEG bytes first (shortest hold-still), the sharpest frame
  becomes the reference and frames >20% blurrier are dropped; alignment adds a 3x3 tile shift
  field (follows hand-held rotation); per-pixel ±1 px refinement over 9 candidates; Catmull-Rom
  resampling (bilinear sub-pixel fetches blurred every merge); rejection normalised to the
  local-average noise and twice as steep. Rig, ±0.3° rotation: edge energy 0.63 → 0.91.
  Everyday bursts are 3 frames (4 from ISO 800).
- Tone/colour retuned on the rig against the reference (tools/rig/score.py): contrast 1.25,
  midOut 0.225, shadow lift 0.65, highlight 0.40, black point 0.30 × p0.5 (was 0.85), scene
  white point from the 99.5th percentile (+18% headroom), blue gain 0.95 (was 0.91),
  saturation 1.12 + vibrance 0.35, sharpen 0.32 (merged stills; 0.6× on single frames).
  Region error vs reference: luma 8.6 → 6.0, R/B 15% → 12%; p1/p99 0/212 → 7/242 (ref 7/239).

**2026-12-21 (pass 3) — second device test: "got worse"**
- v2 on device: walls R/B 1.36, G/B 1.23 (yellow), black-and-white carpet tinted, dark jackets
  lifted to 72/255 and blotchy, p1 31. Cause: saturation 1.12 × vibrance 0.35 multiplied the
  chroma of cream walls ~1.4x; shadow lift 0.65 raised noise into patches; the merge's
  per-pixel offset search and threshold let noise decide merge/no-merge in flat dark areas.
- Lesson: passes 1-2 were tuned on simulated input (a stock JPEG darkened); it did not predict
  the device. Until real frames are in hand, the default is safe: single frame, vendor edge
  enhancement + NR HQ back on, capture bias -0.5 EV (was -0.9), contrast 1.18, shadow lift
  0.30, black point 0.75 × p0.5, saturation 1.04, vibrance 0.12 (never on bright near-neutrals),
  no built-in yellow lean, sharpen 0.12, scene white point with 30% headroom.
- Detail fusion is off by default (experimental toggle); merge without per-pixel search,
  threshold 3 (uniform merging of flat areas).
- New: Settings → Save original frames writes the HAL JPEGs untouched (EXIF kept) to
  DCIM/smile-originals - the real input the next tuning pass needs.
