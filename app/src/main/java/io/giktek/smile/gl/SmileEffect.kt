package io.giktek.smile.gl

import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceProcessor
import androidx.core.util.Consumer
import java.util.concurrent.Executor

/**
 * Applies our shader to the live viewfinder (and video, when recording).
 *
 * Deliberately NOT targeting IMAGE_CAPTURE. OUTPUT_OPTION_ONE_FOR_ALL_TARGETS gives
 * the effect one surface shared by every target, so including IMAGE_CAPTURE forces
 * the viewfinder up to full sensor resolution — measured at 20 fps for 12.4 MP on a
 * Mali-G52, versus 27 fps at 4.9 MP, with the shader itself costing only ~6 ms.
 *
 * Instead ImageCapture stays outside the effect and keeps its own full-resolution
 * stream, and the captured frame is run through the SAME shader offscreen
 * (GlPassthroughProcessor.processStill). Preview stays cheap, stills stay sharp, and
 * the transform is identical because both compile from SmileShader.
 */
class SmileEffect(
    executor: Executor,
    processor: SurfaceProcessor,
    onError: Consumer<Throwable> = Consumer { },
) : CameraEffect(PREVIEW or VIDEO_CAPTURE, executor, processor, onError) {

    /** Fallback for HALs that cannot configure preview + video together. */
    class PreviewOnly(
        executor: Executor,
        processor: SurfaceProcessor,
        onError: Consumer<Throwable> = Consumer { },
    ) : CameraEffect(PREVIEW, executor, processor, onError)
}
