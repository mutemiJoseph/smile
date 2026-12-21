package io.giktek.smile.gl

import android.opengl.GLES20
import android.opengl.GLES30
import io.giktek.smile.fx.FxParams
import io.giktek.smile.fx.HandMotion
import io.giktek.smile.fx.LiveEffect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Random
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Live flame and lightning, ported from the FX Lab (fxlab/js/fire.js, post.js,
 * effects/flame.js, effects/lightning.js).
 *
 * The flame is a real 2D fluid simulation, not a texture: fuel burns into heat and soot,
 * hot gas rises, curl noise and vorticity confinement make it lick. The hand is painted
 * into the sim each frame as a burner - every finger segment with its own velocity - so
 * fire engulfs whatever shape the hand makes, a fist included, and trails as it moves.
 * Lightning is fractal bolts drawn as ribbons, crawling over the hand's bones.
 *
 * Both draw into an HDR light layer in upright frame coordinates (y up). A bloom pyramid
 * of that layer is both the glow and the light that falls on the scene, which is what
 * makes the effect read as light rather than a sticker. [composite] applies it to any
 * target through a matrix, so viewfinder, video and full-resolution stills match.
 */
class FxRenderer {

    class Target(val w: Int, val h: Int, hdr: Boolean) {
        val tex: Int; val fbo: Int
        init {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0); tex = ids[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            if (hdr) GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0,
                GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
            else GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            for ((k, v) in listOf(GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR,
                GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
                GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE,
                GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE))
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, k, v)
            GLES20.glGenFramebuffers(1, ids, 0); fbo = ids[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex, 0)
        }
        val complete get() = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        fun bind() { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo); GLES20.glViewport(0, 0, w, h) }
        /**
         * For a pass that rewrites every pixel. A tile GPU otherwise loads the old
         * contents first, for nothing: with 25 passes a frame that doubles the cost.
         */
        fun bindDiscard() { bind(); GLES30.glInvalidateFramebuffer(GLES20.GL_FRAMEBUFFER, 1, DISCARD, 0) }
        fun clear(r: Float = 0f, g: Float = 0f, b: Float = 0f) {
            bind(); GLES20.glClearColor(r, g, b, 0f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }
        private val DISCARD = intArrayOf(GLES20.GL_COLOR_ATTACHMENT0)
        fun release() {
            GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
        }
    }

    private class Pair2(w: Int, h: Int) {
        var read = Target(w, h, true); var write = Target(w, h, true)
        fun swap() { val t = read; read = write; write = t }
        fun release() { read.release(); write.release() }
    }

    private class Prog(fragment: String, vertex: String = VERTEX) {
        val id = link(vertex, fragment)
        private val loc = HashMap<String, Int>()
        val aPos = GLES20.glGetAttribLocation(id, "aPos")
        fun u(n: String) = loc.getOrPut(n) { GLES20.glGetUniformLocation(id, n) }
        fun use() = apply { GLES20.glUseProgram(id) }
        fun f(n: String, v: Float) = apply { GLES20.glUniform1f(u(n), v) }
        fun v2(n: String, x: Float, y: Float) = apply { GLES20.glUniform2f(u(n), x, y) }
        fun v3(n: String, x: Float, y: Float, z: Float) = apply { GLES20.glUniform3f(u(n), x, y, z) }
        fun tex(n: String, unit: Int, t: Int) = apply {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glUniform1i(u(n), unit)
        }
        fun draw() {
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPos)
        }
        fun release() = GLES20.glDeleteProgram(id)
    }

    /** False when this GPU cannot render to half-float targets: the sim cannot run. */
    var supported = true; private set
    private var prog: Map<String, Prog>? = null
    private var W = 0; private var H = 0              // light layer
    private var vw = 0; private var vh = 0            // velocity grid
    private var vel: Pair2? = null; private var pre: Pair2? = null; private var field: Pair2? = null
    private var div: Target? = null; private var curl: Target? = null
    private var emit: Target? = null
    private var light: Pair2? = null; private var dist: Target? = null
    private val down = ArrayList<Target>(); private val up = ArrayList<Target>()
    private var bloom: Target? = null
    /** What the light is this frame: the fire's output, or the lightning layer. */
    private var lit: Target? = null
    private var snapLight: Target? = null; private var snapBloom: Target? = null; private var snapDist: Target? = null
    private var snapSpill = 0f; private var snapGlow = 0f
    private var spill = 1.1f; private var glow = 0.5f
    private val motion = HandMotion()
    private var time = 0f
    private var ign = 0f
    private var live = LiveEffect.OFF

    /** How much effect is showing, 0..1; drives the sound. */
    var level = 0f; private set
    /** Counts the moments fire catches and arcs reconnect, for the one-shot sounds. */
    var ignitions = 0; private set
    var zaps = 0; private set
    /** Something is on screen, so [composite] must run. */
    val active get() = live != LiveEffect.OFF && prog != null && level > 0.003f

    private fun ensure(aspect: Float): Boolean {
        if (!supported) return false
        val w = LAYER_W; val h = (LAYER_W / aspect).toInt().coerceIn(240, 1600) and 1.inv()
        if (prog != null && w == W && h == H) return true
        val exts = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
        if ("GL_EXT_color_buffer_float" !in exts && "GL_EXT_color_buffer_half_float" !in exts) { supported = false; return false }
        if (prog == null) prog = programs()
        releaseTargets()
        W = w; H = h
        vw = CELLS; vh = max(8, (CELLS.toFloat() * h / w).toInt())
        vel = Pair2(vw, vh); pre = Pair2(vw, vh)
        field = Pair2(vw * 2, vh * 2)
        div = Target(vw, vh, true); curl = Target(vw, vh, true)
        emit = Target(vw, vh, false)
        light = Pair2(W, H)
        dist = Target(W / 4, H / 4, true)
        if (!vel!!.read.complete) { releaseTargets(); supported = false; return false }
        var lw = W / 2; var lh = H / 2; var i = 0
        while (i < 4 && lw >= 8 && lh >= 8) {
            down += Target(lw, lh, true); up += Target(lw, lh, true)
            lw /= 2; lh /= 2; i++
        }
        for (p in listOf(vel!!, pre!!, field!!, light!!)) { p.read.clear(); p.write.clear() }
        dist!!.clear()
        return true
    }

    /** Advances the effect one frame. Called once per camera frame, on the GL thread. */
    fun step(effect: LiveEffect, hand: io.giktek.smile.fx.HandTracker.Hand?, nowMs: Long, dtIn: Float, p: FxParams, aspect: Float) {
        if (effect == LiveEffect.OFF) {
            if (live != LiveEffect.OFF) { live = effect; level = 0f; ign = 0f; motion.reset() }
            return
        }
        if (!ensure(aspect)) return
        if (effect != live) {
            live = effect; ign = 0f
            for (q in listOf(vel!!, pre!!, field!!, light!!)) { q.read.clear(); q.write.clear() }
            dist!!.clear()
        }
        val dt = dtIn.coerceIn(0.008f, 0.05f)
        time = (time + dt) % 2000f
        val f = motion.at(hand, nowMs, W, H)
        GLES20.glDisable(GLES20.GL_BLEND)
        if (effect == LiveEffect.FLAME) {
            flame(f, dt, p); spill = 1.1f; glow = 0.5f
        } else {
            lightning(f, nowMs, p); spill = 1.6f; glow = 0.45f
        }
        bloomPass()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    // ------------------------------------------------------------------ flame

    private val emitVerts: FloatBuffer = ByteBuffer.allocateDirect(4 * 10 * 6 * 32)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var emitCount = 0

    /** One soft capsule of burner, A to B, in cells. fuel 0..1; velocity in cells/s. */
    private fun capsule(ax: Float, ay: Float, bx: Float, by: Float, r: Float, fuel: Float, vx: Float, vy: Float) {
        val pad = r + 1f
        val x0 = min(ax, bx) - pad; val x1 = max(ax, bx) + pad
        val y0 = min(ay, by) - pad; val y1 = max(ay, by) + pad
        val ex = vx / VRANGE + 0.5f; val ey = vy / VRANGE + 0.5f
        fun v(x: Float, y: Float) {
            emitVerts.put(x).put(y).put(ax).put(ay).put(bx).put(by).put(r).put(fuel).put(ex).put(ey)
        }
        v(x0, y0); v(x1, y0); v(x0, y1); v(x0, y1); v(x1, y0); v(x1, y1)
        emitCount += 6
    }

    private fun flame(f: HandMotion.Frame?, dt: Float, p: FxParams) {
        val target = if (f != null) 1f else 0f
        val prev = ign
        ign += (target - ign) * (1f - exp(-dt * (if (target > ign) 6f else 3f)))
        if (prev < 0.05f && ign >= 0.05f) ignitions++
        level = ign

        val e = emit!!
        e.clear(0f, 0.5f, 0.5f)
        // Scale the physics by the hand's size, so a near hand has a big fire and a far
        // hand a small one, with the proportions the lab tuned at 44 cells per hand.
        var g = 1f
        if (f != null) {
            val cell = vw.toFloat() / W
            g = (f.size * cell / 44f).coerceIn(0.35f, 2.2f)
            fun cx(i: Int) = f.px[i * 2] * cell
            fun cy(i: Int) = f.px[i * 2 + 1] * cell
            fun vx(i: Int) = f.vel[i * 2] * vw * 0.6f
            fun vy(i: Int) = f.vel[i * 2 + 1] * vh * 0.6f
            // The jet leans with the palm but never drives fire down: fire does not hang.
            val jx = f.nx * 31f * g; val jy = max(f.ny, 0.2f) * 31f * g
            val s = f.size * cell
            emitVerts.clear(); emitCount = 0
            val palmR = s * 0.26f
            val mv = vx(9) + jx; val mu = vy(9) + jy
            for ((a, b) in PALM) capsule(cx(a), cy(a), cx(b), cy(b), palmR, ign, mv, mu)
            val r = s * 0.15f * p.flameWidth
            for (fg in FINGERS) for (k in 0 until fg.size - 1) {
                val a = fg[k]; val b = fg[k + 1]
                capsule(cx(a), cy(a), cx(b), cy(b), r * (1f - k * 0.1f), ign * 0.85f * (1f - k * 0.1f),
                    vx(b) + jx * 0.6f, vy(b) + jy * 0.6f)
            }
            emitVerts.position(0)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            val q = prog!!["emit"]!!.use().v2("uGrid", vw.toFloat(), vh.toFloat())
            val aA = GLES20.glGetAttribLocation(q.id, "aSeg"); val aR = GLES20.glGetAttribLocation(q.id, "aPaint")
            GLES20.glEnableVertexAttribArray(q.aPos); GLES20.glEnableVertexAttribArray(aA); GLES20.glEnableVertexAttribArray(aR)
            emitVerts.position(0); GLES20.glVertexAttribPointer(q.aPos, 2, GLES20.GL_FLOAT, false, 40, emitVerts)
            emitVerts.position(2); GLES20.glVertexAttribPointer(aA, 4, GLES20.GL_FLOAT, false, 40, emitVerts)
            emitVerts.position(6); GLES20.glVertexAttribPointer(aR, 4, GLES20.GL_FLOAT, false, 40, emitVerts)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, emitCount)
            GLES20.glDisableVertexAttribArray(q.aPos); GLES20.glDisableVertexAttribArray(aA); GLES20.glDisableVertexAttribArray(aR)
            GLES20.glDisable(GLES20.GL_BLEND)
        }
        simStep(dt, g, p)

        val fl = field!!.read
        // Finer than the field, on purpose: brightness is a steep curve of temperature,
        // so it must be taken per pixel from the interpolated field. Interpolating the
        // finished light instead shows the grid as hard stair-steps around the flame.
        val out = light!!.write
        out.bindDiscard()
        prog!!["fireLight"]!!.use().tex("uField", 0, fl.tex).f("uGain", p.brightness).f("uBlue", 0.25f).f("uHue", p.hue).draw()
        light!!.swap()
        lit = light!!.read
        dist!!.bindDiscard()
        prog!!["haze"]!!.use().tex("uField", 0, fl.tex).v2("uPx", 1f / fl.w, 1f / fl.h)
            .f("uHaze", 1f).f("uSmoke", 0.6f).f("uTime", time).draw()
    }

    private fun simStep(dt: Float, g: Float, p: FxParams) {
        val P = prog!!
        val vr = vel!!; val pr = pre!!; val fd = field!!
        val px = 1f / vw; val py = 1f / vh
        fun cell(q: Prog) = q.v2("uPx", px, py)
        // 1-2. scalars: advect, burn, cool, emit
        fd.write.bindDiscard()
        P["scalar"]!!.use().tex("uField", 0, fd.read.tex).tex("uVel", 1, vr.read.tex).tex("uEmit", 2, emit!!.tex)
            .v2("uVelPx", px, py).f("uDt", dt).f("uBurn", 7f).f("uHeat", 1.9f).f("uSoot", 0.7f)
            .f("uCool", p.cooling).f("uFuel", p.fuel).f("uPilot", 0.55f).draw()
        fd.swap()
        // 3. velocity: advect, buoyancy, turbulence, the hand's own motion
        vr.write.bindDiscard()
        cell(P["vel"]!!.use().tex("uVel", 0, vr.read.tex).tex("uField", 1, fd.read.tex).tex("uEmit", 2, emit!!.tex))
            .f("uDt", dt).f("uBuoy", 420f * g).f("uWeight", 18f * g).f("uTurb", p.turbulence * g)
            .f("uTime", time).f("uNoiseScale", 9f * g).f("uVRange", VRANGE).draw()
        vr.swap()
        curl!!.bindDiscard()
        cell(P["curl"]!!.use().tex("uVel", 0, vr.read.tex)).draw()
        vr.write.bindDiscard()
        cell(P["vort"]!!.use().tex("uVel", 0, vr.read.tex).tex("uCurl", 1, curl!!.tex)).f("uEps", 8f * g).f("uDt", dt).draw()
        vr.swap()
        // 4. projection
        div!!.bindDiscard()
        cell(P["div"]!!.use().tex("uVel", 0, vr.read.tex)).draw()
        pr.write.bindDiscard()
        P["scale"]!!.use().tex("uIn", 0, pr.read.tex).f("uK", 0.8f).draw()
        pr.swap()
        val j = P["jacobi"]!!
        cell(j.use()).tex("uDiv", 1, div!!.tex)
        repeat(JACOBI) {
            pr.write.bindDiscard()
            j.tex("uP", 0, pr.read.tex).draw()
            pr.swap()
        }
        vr.write.bindDiscard()
        cell(P["grad"]!!.use().tex("uVel", 0, vr.read.tex).tex("uP", 1, pr.read.tex)).draw()
        vr.swap()
    }

    // -------------------------------------------------------------- lightning

    private class Spark(val bone: IntArray, val f: Float, val o: Float, val ang: Float, val len: Float, val seed: Long, val until: Float)

    private val sparks = ArrayList<Spark>()
    private val rnd = Random(11)
    private var nextJoin = 0f; private var joinUntil = 0f; private var joinSeed = 0L
    private var strike = -1; private var strikeAng = 0f; private var strikeLen = 0f
    private val ribbons: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 6 * MAX_SEGMENTS)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var ribbonVerts = 0

    /** Midpoint displacement: split, push the midpoint sideways, recurse. */
    private fun bolt(ax: Float, ay: Float, bx: Float, by: Float, jag: Float, depth: Int, r: Random,
                     branchP: Float, width: Float, k: Float) {
        if (depth == 0) { ribbon(ax, ay, bx, by, width, k); return }
        val mx = (ax + bx) / 2; val my = (ay + by) / 2
        val l = hypot(bx - ax, by - ay).coerceAtLeast(0.001f)
        val off = (r.nextFloat() - 0.5f) * l * jag
        val nx = -(by - ay) / l; val ny = (bx - ax) / l
        val qx = mx + nx * off; val qy = my + ny * off
        bolt(ax, ay, qx, qy, jag, depth - 1, r, branchP, width, k)
        if (branchP > 0f && depth > 2 && r.nextFloat() < branchP) {
            val a = atan2(by - ay, bx - ax) + (r.nextFloat() - 0.5f) * 1.8f
            val bl = l * (0.3f + r.nextFloat() * 0.4f)
            bolt(qx, qy, qx + cos(a) * bl, qy + sin(a) * bl, jag, depth - 2, r, 0f, width * 0.6f, k * 0.55f)
        }
        bolt(qx, qy, bx, by, jag, depth - 1, r, branchP, width, k)
    }

    private fun ribbon(ax: Float, ay: Float, bx: Float, by: Float, width: Float, k: Float) {
        if (ribbonVerts + 6 > MAX_SEGMENTS * 6) return
        val l = hypot(bx - ax, by - ay).coerceAtLeast(0.001f)
        // Overlap each segment a little: the ribbon must not break at the bends.
        val ex = (bx - ax) / l * width * 0.4f; val ey = (by - ay) / l * width * 0.4f
        val nx = -(by - ay) / l * width; val ny = (bx - ax) / l * width
        val x0 = ax - ex; val y0 = ay - ey; val x1 = bx + ex; val y1 = by + ey
        fun v(x: Float, y: Float, s: Float) { ribbons.put(x).put(y).put(s).put(k) }
        v(x0 + nx, y0 + ny, 1f); v(x0 - nx, y0 - ny, -1f); v(x1 + nx, y1 + ny, 1f)
        v(x1 + nx, y1 + ny, 1f); v(x0 - nx, y0 - ny, -1f); v(x1 - nx, y1 - ny, -1f)
        ribbonVerts += 6
    }

    private fun lightning(f: HandMotion.Frame?, nowMs: Long, p: FxParams) {
        val t = time
        level = if (f != null) 0.8f else (level - 0.08f).coerceAtLeast(0f)
        ribbons.clear(); ribbonVerts = 0
        if (f != null) {
            val width = max(1.5f, f.size / 70f)
            sparks.removeAll { t >= it.until || it.until - t > 1f }
            while (sparks.size < p.sparks) {
                sparks += Spark(BONES[rnd.nextInt(BONES.size)], rnd.nextFloat(), (rnd.nextFloat() - 0.5f) * 0.25f,
                    rnd.nextFloat() * 6.283f, f.size * p.sparkLength * (0.4f + rnd.nextFloat()), rnd.nextLong(),
                    t + 0.08f * (0.5f + rnd.nextFloat()))
            }
            val flash = 0.55f + 0.45f * rnd.nextFloat()
            for (sp in sparks) {
                val ax = f.px[sp.bone[0] * 2]; val ay = f.px[sp.bone[0] * 2 + 1]
                val bx = f.px[sp.bone[1] * 2]; val by = f.px[sp.bone[1] * 2 + 1]
                val dx = bx - ax; val dy = by - ay; val l = hypot(dx, dy).coerceAtLeast(1f)
                val sx = ax + dx * sp.f - dy / l * sp.o * f.size * 0.4f
                val sy = ay + dy * sp.f + dx / l * sp.o * f.size * 0.4f
                // A new path a few times over its life: sparks writhe.
                val r = Random(sp.seed + (t * 40f).toLong())
                bolt(sx, sy, sx + cos(sp.ang) * sp.len, sy + sin(sp.ang) * sp.len, 0.38f, 4, r, 0.06f, width, flash)
            }
            // Reconnect: every so often one arc snaps across the fingertips, briefly.
            if (t > nextJoin || nextJoin - t > 10f) {
                joinUntil = t + HOLD
                nextJoin = t + p.reconnectEvery * (0.6f + rnd.nextFloat() * 0.8f)
                joinSeed = rnd.nextLong()
                strike = if (rnd.nextFloat() < 0.6f) rnd.nextInt(5) else -1
                strikeAng = (rnd.nextFloat() - 0.5f) * 1.2f; strikeLen = 1.5f + rnd.nextFloat() * 2f
                zaps++
            }
            if (t < joinUntil) {
                val k = 1f - (joinUntil - t) / HOLD
                val r = Random(joinSeed + (t * 30f).toLong())
                val s = 0.6f + 0.4f * exp(-k * 3f)
                val tips = intArrayOf(4, 8, 12, 16, 20)
                for (i in 0 until 4) bolt(f.px[tips[i] * 2], f.px[tips[i] * 2 + 1], f.px[tips[i + 1] * 2], f.px[tips[i + 1] * 2 + 1],
                    0.38f, 5, r, 0.12f, width * 1.2f, s)
                if (strike >= 0) {
                    val fx = f.px[tips[strike] * 2]; val fy = f.px[tips[strike] * 2 + 1]
                    val a = atan2(fy - f.px[19], fx - f.px[18]) + strikeAng
                    val len = f.size * strikeLen
                    bolt(fx, fy, fx + cos(a) * len, fy + sin(a) * len, 0.45f, 5, r, 0.18f, width * 1.2f, s)
                }
            }
        }
        val lg = light!!
        lg.write.clear()
        if (ribbonVerts > 0) {
            // MAX, not add: where segments overlap at a bend the line must not bead.
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
            GLES30.glBlendEquation(GLES30.GL_MAX)
            val c = FxParams.COLORS[p.color.coerceIn(0, FxParams.COLORS.lastIndex)].second
            val q = prog!!["ribbon"]!!.use().v2("uGrid", W.toFloat(), H.toFloat()).v3("uColor", c[0], c[1], c[2]).f("uPower", p.power)
            val aS = GLES20.glGetAttribLocation(q.id, "aS")
            GLES20.glEnableVertexAttribArray(q.aPos); GLES20.glEnableVertexAttribArray(aS)
            ribbons.position(0); GLES20.glVertexAttribPointer(q.aPos, 2, GLES20.GL_FLOAT, false, 16, ribbons)
            ribbons.position(2); GLES20.glVertexAttribPointer(aS, 2, GLES20.GL_FLOAT, false, 16, ribbons)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, ribbonVerts)
            GLES20.glDisableVertexAttribArray(q.aPos); GLES20.glDisableVertexAttribArray(aS)
            GLES30.glBlendEquation(GLES20.GL_FUNC_ADD)
        }
        // Afterglow: the sensor keeps a fading image of the arc.
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
        prog!!["scale"]!!.use().tex("uIn", 0, lg.read.tex).f("uK", p.afterglow).draw()
        GLES20.glDisable(GLES20.GL_BLEND)
        lg.swap()
        lit = lg.read
    }

    // ------------------------------------------------------------------- light

    private fun bloomPass() {
        val P = prog!!
        var from = lit ?: return
        val d = P["down"]!!
        for (t in down) {
            t.bindDiscard()
            d.use().tex("uIn", 0, from.tex).v2("uPx", 0.5f / from.w, 0.5f / from.h).draw()
            from = t
        }
        val u = P["up"]!!
        var cur = down.last()
        for (i in down.size - 2 downTo 0) {
            up[i].bindDiscard()
            u.use().tex("uIn", 0, cur.tex).tex("uSkip", 1, down[i].tex).v2("uPx", 0.5f / cur.w, 0.5f / cur.h).draw()
            cur = up[i]
        }
        bloom = cur
    }

    /** Keeps this frame's light for a photo: the still arrives long after the shutter. */
    fun snapshot() {
        val l = lit ?: return
        val b = bloom ?: return
        if (snapLight?.w != l.w || snapLight?.h != l.h || snapBloom?.w != b.w) {
            snapLight?.release(); snapBloom?.release(); snapDist?.release()
            snapLight = Target(l.w, l.h, true); snapBloom = Target(b.w, b.h, true); snapDist = Target(dist!!.w, dist!!.h, true)
        }
        val copy = prog!!["scale"]!!
        GLES20.glDisable(GLES20.GL_BLEND)
        snapLight!!.bind(); copy.use().tex("uIn", 0, l.tex).f("uK", 1f).draw()
        snapBloom!!.bind(); copy.use().tex("uIn", 0, b.tex).f("uK", 1f).draw()
        snapDist!!.bind(); copy.use().tex("uIn", 0, dist!!.tex).f("uK", if (live == LiveEffect.FLAME) 1f else 0f).draw()
        snapSpill = spill; snapGlow = glow; hasSnapshot = true
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }
    var hasSnapshot = false; private set
    fun clearSnapshot() { hasSnapshot = false }

    /**
     * Draws the camera image lit by the effect to the bound framebuffer. [toUpright] maps
     * target coordinates to upright frame coordinates (see FxTransform).
     */
    fun composite(camTex: Int, width: Int, height: Int, toUpright: FloatArray, frozen: Boolean = false) {
        val q = prog!!["composite"]!!.use()
        GLES20.glUniformMatrix3fv(q.u("uToUp"), 1, false, toUpright, 0)
        val n = down.size.coerceAtLeast(1).toFloat()
        q.v2("uRes", width.toFloat(), height.toFloat())
            .tex("uCam", 0, camTex)
            .tex("uLight", 1, (if (frozen) snapLight else lit)!!.tex)
            .tex("uBloom", 2, (if (frozen) snapBloom else bloom)!!.tex)
            .tex("uDist", 3, (if (frozen) snapDist else dist)!!.tex)
            .f("uSpill", (if (frozen) snapSpill else spill) / n)
            .f("uGlow", (if (frozen) snapGlow else glow) / n)
            .draw()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun releaseTargets() {
        listOf(vel, pre, field, light).forEach { it?.release() }
        listOf(div, curl, emit, dist).forEach { it?.release() }
        lit = null
        vel = null; pre = null; field = null; light = null; div = null; curl = null; emit = null; dist = null
        down.forEach { it.release() }; up.forEach { it.release() }; down.clear(); up.clear(); bloom = null
    }

    fun release() {
        releaseTargets()
        snapLight?.release(); snapBloom?.release(); snapDist?.release()
        snapLight = null; snapBloom = null; snapDist = null; hasSnapshot = false
        prog?.values?.forEach { it.release() }; prog = null
        W = 0; H = 0
    }

    private companion object {
        /** Velocity cells across the frame; the scalar field runs at twice this. */
        const val CELLS = 112
        const val JACOBI = 8
        /** Light layer width. The stream is 720p wide at most; light is soft. */
        const val LAYER_W = 480
        const val HOLD = 0.14f
        const val MAX_SEGMENTS = 2400
        /** Emitter velocity encoding: v / VRANGE + 0.5, cells per second. */
        const val VRANGE = 1200f

        val PALM = listOf(0 to 5, 0 to 9, 0 to 13, 0 to 17, 5 to 9, 9 to 13, 13 to 17)
        val FINGERS = listOf(intArrayOf(1, 2, 3, 4), intArrayOf(5, 6, 7, 8), intArrayOf(9, 10, 11, 12),
            intArrayOf(13, 14, 15, 16), intArrayOf(17, 18, 19, 20))
        val BONES = listOf(0 to 1, 1 to 2, 2 to 3, 3 to 4, 0 to 5, 5 to 6, 6 to 7, 7 to 8, 9 to 10, 10 to 11, 11 to 12,
            13 to 14, 14 to 15, 15 to 16, 0 to 17, 17 to 18, 18 to 19, 19 to 20, 5 to 9, 9 to 13, 13 to 17, 0 to 9, 0 to 13)
            .map { intArrayOf(it.first, it.second) }

        val QUAD: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

        const val VERTEX = """
            attribute vec2 aPos; varying vec2 vUv;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); vUv = aPos * 0.5 + 0.5; }
        """
        const val HEAD = "precision highp float; precision highp sampler2D; varying vec2 vUv;\n"
        const val NOISE = """
            float hash(vec2 p) { p = fract(p * vec2(123.34, 456.21)); p += dot(p, p + 45.32); return fract(p.x * p.y); }
            float noise(vec2 p) {
                vec2 i = floor(p); vec2 f = fract(p); vec2 u = f * f * (3.0 - 2.0 * f);
                return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), u.x), mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), u.x), u.y);
            }
            float fbm(vec2 p) {
                float v = 0.0; float a = 0.5;
                for (int i = 0; i < 3; i++) { v += a * noise(p); p = p * 2.03 + vec2(1.7, 9.2); a *= 0.5; }
                return v;
            }
        """

        fun programs(): Map<String, Prog> = mapOf(
            "emit" to Prog("""
                precision highp float;
                varying vec2 vP; varying vec4 vSeg; varying vec4 vPaint;
                void main() {
                    vec2 pa = vP - vSeg.xy; vec2 ba = vSeg.zw - vSeg.xy;
                    float h = clamp(dot(pa, ba) / max(dot(ba, ba), 1e-4), 0.0, 1.0);
                    float d = length(pa - ba * h);
                    gl_FragColor = vec4(vPaint.y, vPaint.zw, smoothstep(vPaint.x, vPaint.x * 0.55, d));
                }""", """
                attribute vec2 aPos; attribute vec4 aSeg; attribute vec4 aPaint;
                uniform vec2 uGrid; varying vec2 vP; varying vec4 vSeg; varying vec4 vPaint;
                void main() {
                    vP = aPos; vSeg = aSeg; vPaint = aPaint;
                    gl_Position = vec4(aPos / uGrid * 2.0 - 1.0, 0.0, 1.0);
                }"""),
            "scalar" to Prog(HEAD + """
                uniform sampler2D uField; uniform sampler2D uVel; uniform sampler2D uEmit; uniform vec2 uVelPx; uniform float uDt;
                uniform float uBurn; uniform float uHeat; uniform float uSoot; uniform float uCool; uniform float uFuel; uniform float uPilot;
                void main() {
                    vec2 v = texture2D(uVel, vUv).xy;
                    vec4 f = texture2D(uField, vUv - v * uDt * uVelPx);
                    float T = f.r, F = f.g, S = f.b;
                    float burn = F * min(1.0, uBurn * uDt * smoothstep(0.05, 0.35, T));
                    F -= burn; T += burn * uHeat; S += burn * uSoot;
                    T *= exp(-uCool * uDt * (0.4 + T * T));
                    S *= exp(-1.4 * uDt);
                    F *= exp(-1.2 * uDt);
                    float w = texture2D(uEmit, vUv).r;
                    F += w * uFuel * uDt;
                    // Fire this wide holds its gas over the hand instead of shedding it:
                    // uncapped, a fist heats until the whole flame clips to white.
                    T = min(max(T, w * uPilot), 1.1);
                    gl_FragColor = vec4(T, F, S, 1.0);
                }"""),
            "vel" to Prog(HEAD + NOISE + """
                uniform sampler2D uVel; uniform sampler2D uField; uniform sampler2D uEmit; uniform vec2 uPx; uniform float uDt;
                uniform float uBuoy; uniform float uWeight; uniform float uTurb; uniform float uTime; uniform float uNoiseScale; uniform float uVRange;
                vec2 curlNoise(vec2 p) {
                    float e = 0.2;
                    float n0 = fbm(p), n1 = fbm(p + vec2(0.0, e)), n3 = fbm(p + vec2(e, 0.0));
                    return vec2(n1 - n0, -(n3 - n0)) / e;
                }
                void main() {
                    vec2 v = texture2D(uVel, vUv).xy;
                    v = texture2D(uVel, vUv - v * uDt * uPx).xy * exp(-0.6 * uDt);
                    vec4 f = texture2D(uField, vUv);
                    v.y += (uBuoy * f.r - uWeight * f.b) * uDt;
                    if (f.r > 0.01) {
                        vec2 p = vUv / uPx / uNoiseScale + vec2(0.0, -uTime * 1.7);
                        v += curlNoise(p + vec2(uTime * 0.3, 0.0)) * uTurb * min(f.r, 1.5) * uDt;
                    }
                    vec4 e = texture2D(uEmit, vUv);
                    v = mix(v, (e.gb - 0.5) * uVRange, clamp(e.r * 6.0 * uDt, 0.0, 1.0));
                    gl_FragColor = vec4(v, 0.0, 1.0);
                }"""),
            "curl" to Prog(HEAD + """
                uniform sampler2D uVel; uniform vec2 uPx;
                void main() {
                    float l = texture2D(uVel, vUv - vec2(uPx.x, 0.0)).y, r = texture2D(uVel, vUv + vec2(uPx.x, 0.0)).y;
                    float b = texture2D(uVel, vUv - vec2(0.0, uPx.y)).x, t = texture2D(uVel, vUv + vec2(0.0, uPx.y)).x;
                    gl_FragColor = vec4(0.5 * ((r - l) - (t - b)), 0.0, 0.0, 1.0);
                }"""),
            "vort" to Prog(HEAD + """
                uniform sampler2D uVel; uniform sampler2D uCurl; uniform vec2 uPx; uniform float uEps; uniform float uDt;
                void main() {
                    float l = abs(texture2D(uCurl, vUv - vec2(uPx.x, 0.0)).x), r = abs(texture2D(uCurl, vUv + vec2(uPx.x, 0.0)).x);
                    float b = abs(texture2D(uCurl, vUv - vec2(0.0, uPx.y)).x), t = abs(texture2D(uCurl, vUv + vec2(0.0, uPx.y)).x);
                    float c = texture2D(uCurl, vUv).x;
                    vec2 g = vec2(r - l, t - b) * 0.5;
                    g /= length(g) + 1e-4;
                    gl_FragColor = vec4(texture2D(uVel, vUv).xy + uEps * vec2(g.y, -g.x) * c * uDt, 0.0, 1.0);
                }"""),
            "div" to Prog(HEAD + """
                uniform sampler2D uVel; uniform vec2 uPx;
                void main() {
                    float l = texture2D(uVel, vUv - vec2(uPx.x, 0.0)).x, r = texture2D(uVel, vUv + vec2(uPx.x, 0.0)).x;
                    float b = texture2D(uVel, vUv - vec2(0.0, uPx.y)).y, t = texture2D(uVel, vUv + vec2(0.0, uPx.y)).y;
                    gl_FragColor = vec4(0.5 * (r - l + t - b), 0.0, 0.0, 1.0);
                }"""),
            "jacobi" to Prog(HEAD + """
                uniform sampler2D uP; uniform sampler2D uDiv; uniform vec2 uPx;
                void main() {
                    float l = texture2D(uP, vUv - vec2(uPx.x, 0.0)).x, r = texture2D(uP, vUv + vec2(uPx.x, 0.0)).x;
                    float b = texture2D(uP, vUv - vec2(0.0, uPx.y)).x, t = texture2D(uP, vUv + vec2(0.0, uPx.y)).x;
                    gl_FragColor = vec4((l + r + b + t - texture2D(uDiv, vUv).x) * 0.25, 0.0, 0.0, 1.0);
                }"""),
            "grad" to Prog(HEAD + """
                uniform sampler2D uVel; uniform sampler2D uP; uniform vec2 uPx;
                void main() {
                    float l = texture2D(uP, vUv - vec2(uPx.x, 0.0)).x, r = texture2D(uP, vUv + vec2(uPx.x, 0.0)).x;
                    float b = texture2D(uP, vUv - vec2(0.0, uPx.y)).x, t = texture2D(uP, vUv + vec2(0.0, uPx.y)).x;
                    gl_FragColor = vec4(texture2D(uVel, vUv).xy - 0.5 * vec2(r - l, t - b), 0.0, 1.0);
                }"""),
            "scale" to Prog(HEAD + """
                uniform sampler2D uIn; uniform float uK;
                void main() { gl_FragColor = texture2D(uIn, vUv) * uK; }"""),
            "fireLight" to Prog(HEAD + """
                uniform sampler2D uField; uniform float uGain; uniform float uBlue; uniform float uHue;
                vec3 blackbody(float kelvin) {
                    float t = kelvin / 100.0;
                    float g = clamp((99.4708 * log(t) - 161.1196) / 255.0, 0.0, 1.0);
                    float b = t <= 19.0 ? 0.0 : clamp((138.5177 * log(t - 10.0) - 305.0448) / 255.0, 0.0, 1.0);
                    return vec3(1.0, g, b);
                }
                vec3 hueShift(vec3 c, float h) {
                    float a = h * 6.2832; vec3 k = vec3(0.57735);
                    return c * cos(a) + cross(k, c) * sin(a) + k * dot(k, c) * (1.0 - cos(a));
                }
                void main() {
                    vec4 f = texture2D(uField, vUv);
                    float T = f.r, F = f.g, S = f.b;
                    if (T + F < 0.004) { gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
                    float kel = 900.0 + 1400.0 * clamp(T, 0.0, 1.6);
                    float rad = pow(clamp(T, 0.0, 2.0), 2.6);
                    float lum = rad * (0.35 + 0.65 * clamp(S * 3.0, 0.0, 1.0));
                    vec3 c = blackbody(kel) * lum * uGain;
                    float react = clamp(F * 2.0, 0.0, 1.0) * smoothstep(0.08, 0.5, T) * (1.0 - clamp(S * 4.0, 0.0, 1.0));
                    react *= react;
                    c += vec3(0.10, 0.28, 1.0) * react * uBlue;
                    gl_FragColor = vec4(max(hueShift(c, uHue), 0.0), 1.0);
                }"""),
            "haze" to Prog(HEAD + """
                uniform sampler2D uField; uniform vec2 uPx; uniform float uHaze; uniform float uSmoke; uniform float uTime;
                void main() {
                    float l = texture2D(uField, vUv - vec2(uPx.x * 3.0, 0.0)).r, r = texture2D(uField, vUv + vec2(uPx.x * 3.0, 0.0)).r;
                    float b = texture2D(uField, vUv - vec2(0.0, uPx.y * 3.0)).r, t = texture2D(uField, vUv + vec2(0.0, uPx.y * 3.0)).r;
                    vec2 g = vec2(r - l, t - b);
                    float wob = sin(vUv.y * 180.0 - uTime * 14.0) * 0.5 + 0.5;
                    vec4 f = texture2D(uField, vUv);
                    vec2 off = clamp(g * uHaze * (0.6 + 0.4 * wob) * 0.0025, vec2(-0.004), vec2(0.004));
                    gl_FragColor = vec4(off, min(f.b * uSmoke, 0.6), 1.0);
                }"""),
            "ribbon" to Prog("""
                precision highp float;
                varying vec2 vS; uniform vec3 uColor; uniform float uPower;
                void main() {
                    float x = vS.x * vS.x;
                    vec3 c = uColor * exp(-x * 3.5) * 0.45 + vec3(1.0) * exp(-x * 26.0);
                    gl_FragColor = vec4(c * vS.y * uPower, 1.0);
                }""", """
                attribute vec2 aPos; attribute vec2 aS; uniform vec2 uGrid; varying vec2 vS;
                void main() { vS = aS; gl_Position = vec4(aPos / uGrid * 2.0 - 1.0, 0.0, 1.0); }"""),
            "down" to Prog(HEAD + """
                uniform sampler2D uIn; uniform vec2 uPx;
                void main() {
                    vec3 c = texture2D(uIn, vUv).rgb * 4.0;
                    c += texture2D(uIn, vUv - uPx).rgb + texture2D(uIn, vUv + uPx).rgb;
                    c += texture2D(uIn, vUv + vec2(uPx.x, -uPx.y)).rgb + texture2D(uIn, vUv - vec2(uPx.x, -uPx.y)).rgb;
                    gl_FragColor = vec4(c / 8.0, 1.0);
                }"""),
            "up" to Prog(HEAD + """
                uniform sampler2D uIn; uniform sampler2D uSkip; uniform vec2 uPx;
                void main() {
                    vec3 c = texture2D(uIn, vUv + vec2(-uPx.x * 2.0, 0.0)).rgb;
                    c += texture2D(uIn, vUv + vec2(-uPx.x, uPx.y)).rgb * 2.0;
                    c += texture2D(uIn, vUv + vec2(0.0, uPx.y * 2.0)).rgb;
                    c += texture2D(uIn, vUv + vec2(uPx.x, uPx.y)).rgb * 2.0;
                    c += texture2D(uIn, vUv + vec2(uPx.x * 2.0, 0.0)).rgb;
                    c += texture2D(uIn, vUv + vec2(uPx.x, -uPx.y)).rgb * 2.0;
                    c += texture2D(uIn, vUv + vec2(0.0, -uPx.y * 2.0)).rgb;
                    c += texture2D(uIn, vUv + vec2(-uPx.x, -uPx.y)).rgb * 2.0;
                    gl_FragColor = vec4(c / 12.0 + texture2D(uSkip, vUv).rgb, 1.0);
                }"""),
            "composite" to Prog("""
                precision highp float; precision highp sampler2D;
                uniform sampler2D uCam; uniform sampler2D uLight; uniform sampler2D uBloom; uniform sampler2D uDist;
                uniform mat3 uToUp; uniform vec2 uRes; uniform float uSpill; uniform float uGlow;
                void main() {
                    vec2 fn = gl_FragCoord.xy / uRes;
                    vec2 up = (uToUp * vec3(fn, 1.0)).xy;
                    vec4 d = texture2D(uDist, up);
                    // uToUp's linear part is a rotation or flip, so its transpose undoes it.
                    vec2 off = vec2(dot(uToUp[0].xy, d.xy), dot(uToUp[1].xy, d.xy));
                    vec3 cam = texture2D(uCam, fn + off).rgb * exp(-d.z);
                    vec3 bl = texture2D(uBloom, up).rgb;
                    vec3 e = texture2D(uLight, up).rgb + bl * uGlow;
                    vec3 x = cam * (1.0 + uSpill * bl) + e;
                    // A soft shoulder for the added light only: the rest of the picture
                    // must come through untouched.
                    const float k = 0.82;
                    vec3 over = max(x - k, 0.0);
                    vec3 soft = min(x, k) + (1.0 - k) * (1.0 - exp(-over / (1.0 - k)));
                    float w = clamp(dot(e + bl, vec3(0.33)) * 6.0, 0.0, 1.0);
                    gl_FragColor = vec4(mix(min(x, 1.0), soft, w), 1.0);
                }"""),
        )

        fun link(vs: String, fs: String): Int {
            fun compile(t: Int, s: String) = GLES20.glCreateShader(t).also {
                GLES20.glShaderSource(it, s); GLES20.glCompileShader(it)
                val st = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, st, 0)
                require(st[0] == GLES20.GL_TRUE) { "fx shader: ${GLES20.glGetShaderInfoLog(it)}\n$s" }
            }
            val p = GLES20.glCreateProgram()
            val v = compile(GLES20.GL_VERTEX_SHADER, vs); val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            val st = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
            require(st[0] == GLES20.GL_TRUE) { "fx link: ${GLES20.glGetProgramInfoLog(p)}" }
            GLES20.glDeleteShader(v); GLES20.glDeleteShader(f)
            return p
        }
    }
}
