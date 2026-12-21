// Tracking: MediaPipe 1.1.1 (the same release and models as the Android app), with
// One Euro-smoothed tracks (track.js) predicted to the moment each frame is drawn.
import {
  FilesetResolver, HandLandmarker, FaceLandmarker, PoseLandmarker, ImageSegmenter,
} from 'https://cdn.jsdelivr.net/npm/@mediapipe/tasks-vision@1.1.1/vision_bundle.mjs';
import { HandTracker, SetTracker } from './track.js';

/** Selfie multiclass labels, in mask order. */
export const SEGMENT_CLASSES = ['background', 'hair', 'body-skin', 'face-skin', 'clothes', 'others'];
export const HAND_CONNECTIONS = HandLandmarker.HAND_CONNECTIONS;
export const POSE_CONNECTIONS = PoseLandmarker.POSE_CONNECTIONS;
export const FACE_TESSELATION = FaceLandmarker.FACE_LANDMARKS_TESSELATION;

/**
 * MediaPipe's GPU delegate can fail SILENTLY: it loads, then returns no landmarks.
 * Found on an Intel HD 5500 with Mesa. So the CPU is the default and the GPU is
 * opt-in (?gpu=1 or the GPU toggle), and it is self-checked before it is trusted.
 */
export function gpuWanted() {
  try {
    if (new URLSearchParams(location.search).get('gpu') === '1') return true;
    return localStorage.getItem('fx.gpu') === '1';
  } catch { return false; }
}

/** Longest side of the frames given to the models; they work at 192-256 px internally. */
const INFER_SIZE = 640;
const M = 'https://storage.googleapis.com/mediapipe-models/';
const MODELS = {
  hand: M + 'hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task',
  face: M + 'face_landmarker/face_landmarker/float16/1/face_landmarker.task',
  pose: M + 'pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task',
  segment: M + 'image_segmenter/selfie_multiclass_256x256/float32/latest/selfie_multiclass_256x256.tflite',
};
const WASM = 'https://cdn.jsdelivr.net/npm/@mediapipe/tasks-vision@1.1.1/wasm';

/**
 * Tracking. Inference runs on the main thread (a Web Worker was tried: MediaPipe's
 * model build never returned inside one), so it is kept from stalling rendering:
 *  - frames are downscaled to INFER_SIZE before inference;
 *  - inference is ADAPTIVE: when it costs more than ~1/3 of a frame, it runs only
 *    every few frames, and the One Euro tracker predicts the frames in between - the
 *    picture (and any recording) stays smooth, and effects stay on the hand.
 */
export class Vision {
  constructor(onStatus) {
    this.status = onStatus || (() => {});
    this.tasks = {};          // kind -> delegate, once loaded
    this.models = {};
    this.failed = {};
    this.loading = {};
    this.ms = {};
    this.hz = 0;
    this.results = {};
    this.handT = new HandTracker();
    this.faceT = new SetTracker([1.0, 2.5, 1.2]);
    this.poseT = new SetTracker([1.0, 2.0, 1.2]);
    this.faceBlend = {};
    this._stamps = [];
    this._frame = 0;
    this._lastTs = 0;
    this._canvas = document.createElement('canvas');
  }

  need(kind) {
    if (this.models[kind] || this.loading[kind] || this.failed[kind]) return;
    this.loading[kind] = (async () => {
      this.status(`loading ${kind} model…`);
      if (!this.fileset) this.fileset = await FilesetResolver.forVisionTasks(WASM);
      for (const delegate of gpuWanted() ? ['GPU', 'CPU'] : ['CPU']) {
        try {
          const base = { baseOptions: { modelAssetPath: MODELS[kind], delegate }, runningMode: 'VIDEO' };
          let t;
          if (kind === 'hand') t = await HandLandmarker.createFromOptions(this.fileset, { ...base, numHands: 2,
            minHandDetectionConfidence: 0.5, minHandPresenceConfidence: 0.5, minTrackingConfidence: 0.5 });
          if (kind === 'face') t = await FaceLandmarker.createFromOptions(this.fileset, { ...base, numFaces: 1, outputFaceBlendshapes: true });
          if (kind === 'pose') t = await PoseLandmarker.createFromOptions(this.fileset, { ...base, numPoses: 1 });
          if (kind === 'segment') t = await ImageSegmenter.createFromOptions(this.fileset, { ...base,
            outputConfidenceMasks: true, outputCategoryMask: false });
          // GPU self-check: MediaPipe's GPU path can load and then return nothing (Intel
          // HD 5500 + Mesa). Two open palms in the sample - none found means broken.
          if (delegate === 'GPU' && kind === 'hand') {
            const img = await new Promise((ok, no) => { const i = new Image(); i.onload = () => ok(i); i.onerror = no; i.src = 'samples/hand.jpg'; });
            if (!(t.detectForVideo(img, this._ts()).landmarks?.length)) {
              t.close(); this.status('GPU self-check found no hands - using CPU'); continue;
            }
          }
          this.models[kind] = t; this.tasks[kind] = delegate;
          this.status(`${kind} ready (${delegate})`);
          return;
        } catch (e) { console.warn(kind, delegate, e); }
      }
      this.failed[kind] = true;
      this.status(`${kind} failed to load`);
    })();
  }

  _ts() { this._lastTs = Math.max(performance.now(), this._lastTs + 1); return this._lastTs; }

  run(source, kinds) {
    kinds.forEach((k) => this.need(k));
    const all = kinds.filter((k) => this.models[k]);
    if (!all.length) return;
    // Per-model cadence. Landmark trackers (hand, face, pose) are cheap and run as
    // often as their cost allows - they carry everything between the slow models.
    // Segmentation is expensive and runs every few frames; whenever it does, the
    // landmark trackers run on the SAME frame, so each mask has exact anchors to
    // warp it by (invisible.js). Running everything together (the old way) made the
    // fast trackers as stale as the slowest model, and the warp had nothing to do.
    this._frame++;
    this._due = this._due || {};
    const interval = (k) => {
      const ms = this.ms[k] || 10;
      return k === 'segment' ? Math.max(2, Math.min(10, Math.round(ms / 8))) : Math.max(1, Math.min(4, Math.round(ms / 20)));
    };
    let ready = all.filter((k) => this._frame >= (this._due[k] || 0));
    if (ready.includes('segment')) ready = [...new Set([...ready, ...all.filter((k) => k !== 'segment')])];
    if (!ready.length) return;
    ready.forEach((k) => { this._due[k] = this._frame + interval(k); });

    const w = source.videoWidth || source.naturalWidth, h = source.videoHeight || source.naturalHeight;
    const s = Math.min(1, INFER_SIZE / Math.max(w, h));
    const cv = this._canvas;
    if (cv.width !== Math.round(w * s)) { cv.width = Math.round(w * s); cv.height = Math.round(h * s); }
    cv.getContext('2d').drawImage(source, 0, 0, cv.width, cv.height);
    const at = performance.now() / 1000;
    const ts = this._ts();
    for (const kind of ready) {
      const t0 = performance.now();
      try {
        if (kind === 'segment') {
          // Letterbox to a square: the model's input is square, and SQUASHING a
          // portrait frame into it made outstretched arms read as background (84%);
          // padded, the same arm reads as person (93%). Masks are cropped back after.
          const side = Math.max(cv.width, cv.height);
          const sq = this._sq || (this._sq = document.createElement('canvas'));
          if (sq.width !== side) { sq.width = side; sq.height = side; }
          const sg = sq.getContext('2d');
          sg.fillStyle = '#000'; sg.fillRect(0, 0, side, side);
          const ox = (side - cv.width) / 2, oy = (side - cv.height) / 2;
          sg.drawImage(cv, ox, oy);
          const r = this.models.segment.segmentForVideo(sq, ts);
          const masks = r.confidenceMasks || [];
          const mw = masks[0]?.width || 0, mh = masks[0]?.height || 0;
          const x0 = Math.round(ox / side * mw), y0 = Math.round(oy / side * mh);
          const cw = Math.max(1, mw - 2 * x0), ch = Math.max(1, mh - 2 * y0);
          const crop = (f) => { const o = new Float32Array(cw * ch); for (let y = 0; y < ch; y++) o.set(f.subarray((y + y0) * mw + x0, (y + y0) * mw + x0 + cw), y * cw); return o; };
          this.results.segment = { w: cw, h: ch, masks: masks.map((m) => crop(m.getAsFloat32Array())) };
          // A grey copy of the very frame the mask was cut from, at mask resolution:
          // lets the cloak re-register the mask against later frames by image content.
          this.results.segmentGray = grayOf(cv, this.results.segment.w, this.results.segment.h);
          this.results.segmentAt = at;
          r.close();
        } else {
          const r = this.models[kind].detectForVideo(cv, ts);
          if (kind === 'hand') this.handT.update({
            landmarks: r.landmarks, world: r.worldLandmarks,
            handedness: (r.handedness || []).map((x) => x[0]?.categoryName || ''),
          }, at);
          if (kind === 'face') {
            this.faceT.update(r.faceLandmarks?.[0] || null, at);
            this.faceBlend = Object.fromEntries((r.faceBlendshapes?.[0]?.categories || []).map((c) => [c.categoryName, c.score]));
          }
          if (kind === 'pose') this.poseT.update(r.landmarks?.[0] || null, at);
        }
      } catch (e) { console.warn('inference', kind, e); }
      const dt = performance.now() - t0;
      this.ms[kind] = this.ms[kind] ? this.ms[kind] * 0.85 + dt * 0.15 : dt;
    }
    const now = performance.now();
    this._stamps.push(now); while (this._stamps.length && now - this._stamps[0] > 1000) this._stamps.shift();
    this.hz = this._stamps.length;
  }

  /** Smoothed, predicted hands with palm geometry (see track.js). */
  handFrames(W, H) { return this.handT.get(performance.now() / 1000, W, H); }
  hands() { return this.handT.get(performance.now() / 1000, 1, 1).map((h) => h.lm); }
  face() { return this.faceT.get(performance.now() / 1000); }
  pose() { return this.poseT.get(performance.now() / 1000); }
}

/** Legacy helper: hand metrics from raw landmarks (pixels). */
export function handInfo(lm, W, H) {
  const P = (i) => ({ x: lm[i].x * W, y: lm[i].y * H });
  const d = (a, b) => Math.hypot(P(a).x - P(b).x, P(a).y - P(b).y);
  const extended = [[8, 6], [12, 10], [16, 14], [20, 18]].filter(([t, p]) => d(t, 0) > d(p, 0) * 1.12).length;
  const palm = [0, 5, 9, 13, 17].map(P);
  return {
    P, size: d(0, 9), open: extended >= 3, extended,
    palm: { x: palm.reduce((s, p) => s + p.x, 0) / 5, y: palm.reduce((s, p) => s + p.y, 0) / 5 },
  };
}

/** Luma of a drawable at w x h, as bytes. */
export function grayOf(src, w, h, scratch) {
  const c = scratch || (grayOf._c || (grayOf._c = document.createElement('canvas')));
  if (c.width !== w || c.height !== h) { c.width = w; c.height = h; }
  const g = c.getContext('2d', { willReadFrequently: true });
  g.drawImage(src, 0, 0, w, h);
  const d = g.getImageData(0, 0, w, h).data;
  const out = new Uint8Array(w * h);
  for (let i = 0; i < w * h; i++) out[i] = (d[i * 4] * 54 + d[i * 4 + 1] * 183 + d[i * 4 + 2] * 19) >> 8;
  return out;
}
