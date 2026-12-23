package com.example.fzlook

import java.nio.ByteBuffer

object Engine {
    const val WIDTH = 4608
    const val HEIGHT = 3456

    init {
        System.loadLibrary("fzlook")
    }

    /** Merged samples keep 4 extra bits, so black and white levels are this much larger. */
    const val MERGED_SCALE = 16f

    /**
     * Merges a burst into [out]. [stride] is in samples. Returns the index of the frame the
     * others were lined up with, and how many frames agreed on average.
     */
    external fun merge(
        frames: Array<ByteBuffer>, width: Int, height: Int, stride: Int,
        black: Float, white: Float, noiseS: Float, noiseO: Float, out: ByteBuffer
    ): FloatArray

    /** Averaged long exposures keep 6 extra bits. */
    const val LONG_SCALE = 64f

    /** Adds one frame to [sum], which holds a 32-bit total for each sample. */
    external fun addFrame(frame: ByteBuffer, width: Int, height: Int, stride: Int, sum: ByteBuffer)

    external fun average(sum: ByteBuffer, width: Int, height: Int, frames: Int, out: ByteBuffer)

    /** Fills [out] (WIDTH * HEIGHT * 2 bytes) with a YUY2 image. */
    external fun render(raw: ByteBuffer, width: Int, height: Int, cfa: IntArray, params: FloatArray, out: ByteArray)
}
