package com.example.fzlook

import java.nio.ByteBuffer

object Engine {
    const val WIDTH = 4608
    const val HEIGHT = 3456

    init {
        System.loadLibrary("fzlook")
    }

    /** Fills [out] (WIDTH * HEIGHT * 2 bytes) with a YUY2 image. */
    external fun render(raw: ByteBuffer, width: Int, height: Int, cfa: IntArray, params: FloatArray, out: ByteArray)
}
