package io.giktek.smile.gl

object FxTransform {
    /**
     * Maps a still's render-target coordinates to upright ones. In the still path the
     * FBO's y runs DOWN the bitmap (upload and readback flips cancel), and the bitmap is
     * in sensor orientation, rotated by [rotation] clockwise for display.
     */
    fun stillToUpright(rotation: Int): FloatArray {
        // Each case is written as ux = a*fx + b*fy + c, uyUp = d*fx + e*fy + f.
        val (ux, uy) = when (((rotation % 360) + 360) % 360) {
            90 -> floatArrayOf(0f, -1f, 1f) to floatArrayOf(-1f, 0f, 1f)
            180 -> floatArrayOf(-1f, 0f, 1f) to floatArrayOf(0f, 1f, 0f)
            270 -> floatArrayOf(0f, 1f, 0f) to floatArrayOf(1f, 0f, 0f)
            else -> floatArrayOf(1f, 0f, 0f) to floatArrayOf(0f, -1f, 1f)
        }
        // Column-major: columns are (a, d, 0), (b, e, 0), (c, f, 1).
        return floatArrayOf(ux[0], uy[0], 0f, ux[1], uy[1], 0f, ux[2], uy[2], 1f)
    }

    /**
     * Maps a viewfinder target to upright coordinates, both y up. The video stream is
     * delivered in sensor orientation and rotated by its consumers, so there the target
     * is a quarter turn from what the user sees: fire must rise along the picture's up.
     */
    fun viewToUpright(rotation: Int): FloatArray = when (((rotation % 360) + 360) % 360) {
        90 -> floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 1f, 1f)     // ux = fy, uy = 1 - fx
        270 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 1f, 0f, 1f)    // ux = 1 - fy, uy = fx
        else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    }
}
