# smile FX Lab — live effects, sprites & sound pack

The FX Lab is a browser workbench for designing smile's live camera effects **before**
they ship in the Android app. It runs the same MediaPipe tracking (v1.1.1, the
same models) as the app, on your webcam, a video or a photo, with live sliders
for every effect.

The GPU effects (palm flame, invisibility) are written in the GLSL ES 1.00 dialect
the app's GL pipeline uses, so their shaders port by copy-paste. The line effects
(lightning, skeleton, tracking reveal, cyber face) use Canvas 2D in the lab and need
re-implementing for the app (see *Porting to the app*).

Everything runs locally. There are no API keys and no accounts. On first use, models
download from Google's public CDN.

```
fxlab/
  index.html            the lab UI
  js/main.js            input, render loop, controls, export
  js/vision.js          MediaPipe tasks (hand / face / pose / segmentation)
  js/gl.js              WebGL2 helpers + shared noise GLSL
  js/audio.js           the synthesised sound-effects package
  js/effects/*.js       one file per effect
  samples/hand.jpg      sample input (two open palms)
tools/fxlab-test.mjs    headless smoke test (screenshots + error report)
```

---

## 1. Run it

You need Python 3 and a browser with WebGL2: Chrome, Edge or Firefox on a machine
with a GPU.

```bash
python3 tools/fxlab-serve.py
```

Then open **http://localhost:8765** in Chrome. Webcam access needs `localhost`, or
HTTPS, which is why the lab is served rather than opened as a file.

To use it:

1. Choose an **Input**:
   - **Webcam**: the real test. Allow camera access when Chrome asks.
   - **Open image / video**: any photo or clip, such as a phone recording of yourself.
   - **Sample**: a built-in photo of two open palms. It runs the hand effects with no
     camera.
2. Pick an **Effect**. Its model downloads the first time; the header shows progress.
3. Adjust it under **Tune**. Values are remembered per effect, and **Reset to
   defaults** restores them.
4. Optional checkboxes: **Mirror** (selfie view), **Show tracking points** (raw
   landmarks, useful for debugging), and **Sound**.

**GPU tracking (opt-in).** Tracking runs on the CPU by default. MediaPipe's GPU mode
can fail *silently* on some drivers: it loads, then returns no landmarks at all. It
was found on an Intel HD 5500 with Mesa, where the status said "hand ready (GPU)" and
"Show a hand" stayed up over a photo of two hands. Tick **GPU tracking** (or open
`?gpu=1`) to try the GPU. When the GPU is on, the hand model is first checked against
the sample photo, and if it finds no hands there the lab falls back to the CPU on its
own. The header shows which one is in use: `(CPU)` or `(GPU)`.

The header shows frames per second and the inference time per model. Inference time
is the number that predicts phone performance: under about 50 ms on a laptop GPU is
a good sign.

To stop the server, press `Ctrl+C` in its terminal.

Use `tools/fxlab-serve.py` rather than `python3 -m http.server`: the plain server lets
Chrome cache the lab's modules, and one stale cached file breaks the page after an
update (empty panels, blank stage).

> Inside Claude Code's desktop app, `.claude/launch.json` has an `fxlab` entry that
> starts the same server. The app's built-in browser pane has no WebGL, so open the
> lab in Chrome.

---

## 2. How realism is built (v2)

- **Light pipeline** (`js/post.js`): effects emit HDR light, which is brighter than white,
  rather than painting pixels. A bloom pyramid makes bright light glow, and the same
  light **relights the scene**: skin near a flame turns warm, a hand holding lightning
  goes blue. An afterglow buffer gives camera-like streaks on fast light, a distortion
  buffer drives heat haze and refraction, and a soft shoulder rolls highlights off.
- **Fire** (`js/fire.js`): a GPU fluid simulation, not a drawing. Fuel burns into heat
  and soot, hot gas rises (buoyancy), curl-noise turbulence and vorticity confinement
  add the licking eddies, and a pressure solve keeps it fluid. Colour comes from a
  blackbody temperature ramp, with a faint, see-through blue reaction zone at the
  root. The palm is the burner: it is aimed along the palm's 3D normal, so the flame
  **leans with the palm and then curls upward**, and the hand's motion drags the fire.
- **Tracking** (`js/track.js`): a One Euro filter (jitter-free when still, no lag when
  moving) plus prediction to draw time, and the palm normal from MediaPipe's 3D world
  landmarks. When inference is slow, it runs every few frames and the tracker predicts
  the frames in between, so the picture and recordings stay smooth.
- **Power eyes**: light from inside the iris, clipped by the eyelids (blinks shut it),
  spilling onto the face, pulsing, and trailing as the head moves.
- **Lightning**: channels that re-strike several times before re-forming, with white
  cores, coloured corona and a hand lit by the arc.
- **Invisibility**: refraction through the silhouette (lens-like, strongest at the
  edges), colour fringing and a living ripple. Behind it is the learnt background
  plate, or an inpainted fill textured from outside the edge.
  On a **still photo** there is no background to learn, so the fill is a blur. Use the
  webcam, step aside or press *Capture background now*, and keep the camera still.

## 3. The effects

| Effect | Tracks | What it does | Things to try |
|---|---|---|---|
| **Palm flame** | hands | Open a palm and a live procedural fire ignites on it, with embers, warm light on the hand and an ignition sound. Close the hand to put it out. Works with two hands. | Size, height, turbulence, speed, hue shift (blue or green fire) |
| **Lightning hand** | hands | Fractal bolts arc between fingertips and from the palm, re-forming many times a second, with outward strikes, an electric aura, hum and zaps. | Colour, re-strike rate, jaggedness, branching, strikes |
| **Hand skeleton** | hands | The hand becomes its bones. Skin modes: **X-ray** (back-lit film), **Invisible** (the hand is erased and only floating bones remain) or **Visible**. | Bone thickness, glow, X-ray strength |
| **Tracking reveal** | pose + hands | A tech mesh builds along the person's skeleton, pings every joint and snaps a target frame on, then fades while tracking continues. It re-triggers when someone re-enters the frame. | Build, hold and fade timing; mesh density; *Replay reveal* |
| **Power eyes** | face (478 pts) | A brief wireframe lock-on, then the eyes ignite from within: lid-occluded, blink-aware, spilling light onto the face and trailing as you move. | Colour, intensity, iris size, flare, trail, pulse; *Rescan* |
| **Invisibility** | segmentation / hands | Hides the **whole body**, **clothes only**, **skin only**, **face & hair**, or **hands**, with a Predator-style shimmer at the edges. | Strength, shimmer, mask grow, learning rate, *Show mask*, *Capture background now* |

### How invisibility works

The cloak combines two techniques:

1. **Clean plate.** The lab continuously learns what is behind you from every pixel
   that isn't masked, so moving reveals the background and the plate fills in. For an
   instant, perfect result, step out of frame and press **Capture background now**.
2. **Inpainting.** Wherever no real background has been seen yet (the first frame, a
   still photo, someone who never moves), a GPU push-pull pyramid rebuilds the area
   smoothly from its own surroundings.

Results are best with the camera **on a stand**. The plate is a picture of the
background, so a moving camera makes it stop lining up and the inpainting does more
of the work, which looks like a smooth smear rather than the real background.

---

## 4. Asset packages

### Sound pack

Every sound is **synthesised in code** (Web Audio), so there is nothing to license
and nothing to download. The algorithms port to Android's `AudioTrack`; the fire
sound already runs in the app as `fx/FlameSound.kt`.

| Sound | Type | Used by |
|---|---|---|
| Fire loop | loop | Palm flame |
| Ignition whoosh | one-shot | Palm flame (on ignite) |
| Electric hum | loop | Lightning hand |
| Lightning zap | one-shot | Lightning hand (outward strikes) |
| Tracking scan | one-shot | Tracking reveal, Cyber face |
| Cloak engage | one-shot | Invisibility |
| Cloak shimmer loop | loop | Invisibility |
| Power-eyes hum | loop | Cyber face |

Under **Sound pack**, press ▶ to audition a sound, **WAV** to download it (44.1 kHz,
16-bit mono), or **Download all WAVs** for the whole pack. Exported loops fade in and
out so they can be looped seamlessly.

### Sprite sheets

**Export → Sprite sheet** renders the selected effect on its own, on transparency,
into a PNG grid plus a JSON descriptor (`frames`, `fps`, `frameWidth`,
`frameHeight`, `columns`, plus the params used). It's available for **Palm flame**
(24 frames, 256×384) and **Lightning hand** (16 frames, 384×384), and uses whatever
you've tuned. Sprites are a fallback: the live procedural versions look better, never
repeat and cost less memory, but a sheet is handy for previews, the store listing or
very low-end devices.

### Snapshots and recordings

- **Snapshot**: a PNG of the stage, as shown on screen (mirrored if Mirror is on).
- **Record / Stop**: a WebM video with the effect's sound, for demos and for sharing
  designs.

---

## 5. Test it

### Manual checklist (webcam, in Chrome)

| Effect | Check |
|---|---|
| Palm flame | Open palm → fire ignites with a whoosh. Close it → it dies down. Two hands → two fires. Moving fast → the flame stays on the palm. |
| Lightning | Bolts never hold a shape. Strikes fire outward with a zap. Colour changes apply live. |
| Skeleton | Bones line up with every finger joint in all three skin modes. Invisible: the hand vanishes and the bones float. |
| Reveal | Walk out of frame and back → the reveal replays with the scan sound. |
| Cyber face | The scan sweeps top to bottom. The eyes follow your gaze, not just your head. |
| Invisibility | With the camera on a stand, press *Capture background now* with the frame empty, step in → you disappear. Try each *Hide* option. *Show mask* displays what is being hidden. |
| Sound pack | Every ▶ plays. **Download all WAVs** produces 8 files. |
| Export | Snapshot, Record and Sprite sheet each download files. |

### Automated smoke test (headless)

`tools/fxlab-test.mjs` loads the lab in headless Chrome with software WebGL. It feeds
in the sample photo, runs the effects you list, saves a screenshot of each and prints
each effect's status plus any page errors.

```bash
# terminal 1
python3 tools/fxlab-serve.py
```

```bash
# terminal 2 (all effects, screenshots into ./fxlab-test-out)
node tools/fxlab-test.mjs fxlab-test-out
```

```bash
# a single effect with a parameter set first, waiting longer before the screenshot
WAIT=15000 node tools/fxlab-test.mjs fxlab-test-out skeleton "(()=>{const s=document.querySelector('#params select'); s.value='Invisible'; s.dispatchEvent(new Event('change'));})()"
```

**Invisibility tests:**

```bash
node tools/fxlab-cloak-test.mjs cloak-test-out   # every Hide mode on samples/person.jpg + hands, screenshots with and without the mask
```

```bash
node tools/fxlab-warp-test.mjs                    # mask-tracking accuracy under known motions
```

The warp test moves the palms photo by known amounts (slide, tilt, zoom, combined)
and scores mask overlap (IoU) for three masks: a lagging mask, smile's warped mask, and
an "oracle" moved by the exact known motion, which is the best any method could
reach. Last run:

| Motion | lagging | warped | oracle |
|---|---|---|---|
| slide 160 px | 0.31 | 0.94 | 0.97 |
| zoom 1.15× | 0.67 | 0.91 | 0.96 |
| combined | 0.48 | 0.94 | 0.97 |
| tilt 12° | 0.57 | 0.82 | 0.93 |

It needs Node 18+ (for built-in `fetch` and `WebSocket`) and `google-chrome` on PATH;
set `CHROME=/path/to/chrome` otherwise. Software rendering runs at about 1 fps, so
this checks **correctness, not speed**. Expected output: hand effects report
`burning` / `charged` / `2 hands`, and Cyber face reports `show your face` on the
sample, which has no face in it. Lines containing `W1030 …` or
`Created TensorFlow Lite XNNPACK delegate` are MediaPipe's own informational logging.

---

## 6. Porting to the app

- **GPU effects** (`flame.js`, the cloak in `effects/shared.js`): the fragment
  shaders are GLSL ES 1.00 with the same noise functions as `SmileShader`. Copy the
  shader and the tuned slider values into a class like `fx/PalmFlame.kt`.
- **Line effects** (lightning, skeleton, reveal, cyber face): these use Canvas 2D in
  the lab. On Android, draw them with `android.graphics.Canvas` into a bitmap that is
  uploaded as a texture, or rewrite them as GL line quads.
- **Tracking:** the app uses the same MediaPipe release (`tasks-vision:1.1.1`) and
  models. Landmark coordinates mean the same thing in both.
- **Status of the palm flame in the app:** tracking, flame shader, sound and photo
  and video capture are built. It needs these R8 keep rules (already in
  `app/proguard-rules.pro`): `com.google.mediapipe.**`, `com.google.protobuf.**` and
  `com.google.common.flogger.**`. On the KM5, the GPU delegate made the viewfinder
  stutter. Switching the hand tracker to the CPU delegate is the next step to measure.

---

## Credits

- Tracking: [MediaPipe](https://ai.google.dev/edge/mediapipe) by Google (Apache 2.0),
  with models from Google's public model storage.
- Sample photo `fxlab/samples/hand.jpg`: from
  [Unsplash](https://unsplash.com/photos/person-opening-palms-close-up-photo--v9tsExFF9w),
  under the Unsplash License.
- All sounds are synthesised in `fxlab/js/audio.js`; there are no third-party audio
  assets.

## In the app

Flame and lightning are ported: `app/.../gl/FxRenderer.kt` (fluid sim, bolts, bloom, composite),
`fx/HandTracker.kt` + `fx/HandMotion.kt` (landmarks, One Euro smoothing, prediction),
`fx/EffectSynths.kt` (sound), `ui/EffectsPanel.kt` (control centre). Design in the lab first,
then carry the values across: `fxlab/js/effects/flame.js` params map to `fx/FxParams.kt`.

The phone runs a smaller sim than the lab (112 cells, 8 pressure iterations, one step a frame),
so physics that depend on the grid are scaled by hand size in `FxRenderer.flame()`.

Test without a person: `tools/fxrun.sh <flame|lightning> <open|fist|/device/photo.jpg> <outdir>`.
It writes `files/fxfake` on the phone and prints fps, tracker Hz and segmenter Hz from
`files/gl-events.txt`. **Delete `files/fxfake` afterwards**, or effects keep using the fake hand:

```bash
adb shell rm /sdcard/Android/data/io.giktek.smile/files/fxfake
```

Sound levels are checked by `./gradlew testDebugUnitTest --tests '*EffectSynthsTest*'`
(no clipping, crackle is broadband, fire surges then settles).
