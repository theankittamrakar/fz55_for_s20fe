package com.example.fzlook

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels

/** Everything needed to process a photo later, even after the app has been closed. */
class Shot(
    val name: String,
    val width: Int,
    val height: Int,
    val cfa: IntArray,
    val params: FloatArray, // order: see jni.cpp
    val exifOrientation: Int,
    val takenAt: Long,
    val phoneIso: Int,
    val exposureNs: Long,
    val equivalentMm: Int,
    val flash: Boolean,
    val dateStamp: Boolean,
    val aperture: Float,
    val raw: ByteBuffer // direct, native byte order, no row padding
) {
    fun writeTo(file: File) {
        val part = File(file.path + ".part")
        part.outputStream().use { stream ->
            val out = DataOutputStream(stream.buffered())
            out.writeInt(VERSION)
            out.writeUTF(name)
            out.writeInt(width)
            out.writeInt(height)
            cfa.forEach(out::writeInt)
            out.writeInt(params.size)
            params.forEach(out::writeFloat)
            out.writeInt(exifOrientation)
            out.writeLong(takenAt)
            out.writeInt(phoneIso)
            out.writeLong(exposureNs)
            out.writeInt(equivalentMm)
            out.writeBoolean(flash)
            out.writeBoolean(dateStamp)
            out.writeFloat(aperture)
            out.flush()
            val pixels = raw.duplicate().apply { rewind() }
            while (pixels.hasRemaining()) stream.channel.write(pixels)
            stream.fd.sync()
        }
        if (!part.renameTo(file)) throw IOException("could not save the photo data")
    }

    companion object {
        private const val VERSION = 3

        /** Shots left over from an older app version: zoom became a share of the frame, and the look got settings. */
        private fun upgrade(old: FloatArray): FloatArray {
            old[19] = 26.8f / 28 / maxOf(1f, old[19])
            return old + floatArrayOf(.18f, 1f, 1f, 1f, 1f)
        }

        fun readFrom(file: File): Shot = file.inputStream().use { stream ->
            // Unbuffered on purpose: the pixels are read from the same stream afterwards.
            val input = DataInputStream(stream)
            val version = input.readInt()
            if (version !in 1..VERSION) throw IOException("unknown photo data version")
            val name = input.readUTF()
            val width = input.readInt()
            val height = input.readInt()
            val cfa = IntArray(4) { input.readInt() }
            val params = FloatArray(input.readInt()) { input.readFloat() }.let { if (version < 3) upgrade(it) else it }
            val orientation = input.readInt()
            val takenAt = input.readLong()
            val iso = input.readInt()
            val exposure = input.readLong()
            val mm = input.readInt()
            val flash = input.readBoolean()
            val dateStamp = version >= 2 && input.readBoolean()
            val aperture = if (version >= 3) input.readFloat() else 1.8f
            val raw = ByteBuffer.allocateDirect(width * height * 2).order(ByteOrder.nativeOrder())
            val channel = Channels.newChannel(stream)
            while (raw.hasRemaining()) if (channel.read(raw) < 0) throw IOException("photo data is cut short")
            raw.rewind()
            Shot(name, width, height, cfa, params, orientation, takenAt, iso, exposure, mm, flash, dateStamp, aperture, raw)
        }
    }
}
