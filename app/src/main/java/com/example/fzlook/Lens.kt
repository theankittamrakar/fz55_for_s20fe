package com.example.fzlook

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.util.Size
import kotlin.math.hypot

/** One back camera and what it can do. [mm] is its 35 mm equivalent focal length. */
class Lens(val id: String, val chars: CameraCharacteristics, val mm: Float) {
    private val map = chars[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
    val active: Rect = chars[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!
    val sensorRotation = chars[CameraCharacteristics.SENSOR_ORIENTATION] ?: 90
    val rawSize: Size = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxByOrNull { it.width * it.height }!!
    val previewSize: Size = map.getOutputSizes(SurfaceTexture::class.java)
        .filter { it.width * 3 == it.height * 4 && it.width <= 1440 }.maxByOrNull { it.width } ?: Size(640, 480)
    val isoRange = chars[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]!!
    val timeRange = chars[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]!!
    val focuses = chars[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]
        ?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true
    val closestFocus: Float = chars[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
    val aperture: Float = chars[CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES]?.firstOrNull() ?: 1.8f
    val color1 = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM1]!!.toArray()
    val color2 = chars[CameraCharacteristics.SENSOR_COLOR_TRANSFORM2]!!.toArray()
    val forward1 = chars[CameraCharacteristics.SENSOR_FORWARD_MATRIX1]!!.toArray()
    val forward2 = chars[CameraCharacteristics.SENSOR_FORWARD_MATRIX2]!!.toArray()

    /** Share of this lens's picture that a [zoom] of 28 mm shows. */
    fun viewAt(zoom: Float) = (mm / (28 * zoom)).coerceIn(.05f, 1f)

    private fun ColorSpaceTransform.toArray() =
        DoubleArray(9) { getElement(it % 3, it / 3).toDouble() } // (column, row)
}

/** The lenses this app may use. Samsung usually keeps the telephoto to itself. */
class Lenses(val main: Lens, val wide: Lens?, val tele: Lens?) {
    companion object {
        private const val MAIN_MM = 26.8f

        /** Ids Samsung phones use for lenses they do not list. */
        private val UNLISTED = listOf("4", "20", "21", "23", "50", "52")

        fun find(manager: CameraManager): Lenses {
            val listed = manager.cameraIdList.toList()
            val usable = (listed + UNLISTED).distinct().mapNotNull { id ->
                try {
                    val chars = manager.getCameraCharacteristics(id)
                    val raw = chars[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
                        ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
                    val back = chars[CameraCharacteristics.LENS_FACING] == CameraMetadata.LENS_FACING_BACK
                    if (!raw || !back) return@mapNotNull null
                    val sensor = chars[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]!!
                    val focal = chars[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]!!.first()
                    Lens(id, chars, focal * 43.27f / hypot(sensor.width, sensor.height))
                } catch (e: Exception) {
                    null // not on this phone, or not for us
                }
            }
            val first = usable.firstOrNull { it.id in listed } ?: error("no back camera with RAW")
            return Lenses(
                Lens(first.id, first.chars, MAIN_MM),
                usable.filter { it.mm < MAIN_MM * .7f }.minByOrNull { it.mm },
                usable.filter { it.mm > MAIN_MM * 1.8f }.minByOrNull { it.mm }
            )
        }
    }
}
