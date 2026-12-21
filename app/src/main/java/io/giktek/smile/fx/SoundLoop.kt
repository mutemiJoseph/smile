package io.giktek.smile.fx

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/** Streams a [Synth] to the speaker. All sound is synthesised; there are no audio files. */
class SoundLoop(private val synth: Synth) {
    /** One mono sample at a time, nominally -1..1. */
    interface Synth {
        fun setLevel(v: Float)
        fun next(): Float
    }

    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread(::loop, "smile-fx-sound").apply { start() }
    }

    fun stop() { running = false; thread?.join(300); thread = null }

    private fun loop() {
        val minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(minBuf, RATE / 10 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        val chunk = ShortArray(RATE / 50)          // 20 ms
        try {
            while (running) {
                for (i in chunk.indices) chunk[i] = (synth.next().coerceIn(-1f, 1f) * 26000f).toInt().toShort()
                track.write(chunk, 0, chunk.size)
            }
        } finally {
            runCatching { track.stop(); track.release() }
        }
    }

    companion object { const val RATE = 44100 }
}
