package com.example.fzlook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** Draws each screen at the phone's size into build/screens. The preview itself stays black. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h914dp-xxhdpi")
class ScreenshotTest {
    private fun save(view: View, name: String) {
        ShadowLooper.idleMainLooper()
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val file = File("build/screens/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(file.length() > 1000)
    }

    @Test fun mainScreen() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = activity.window.decorView
        activity.findViewById<View>(R.id.zoomWide).visibility = View.VISIBLE
        activity.onExposure(Reading(200, 16_666_666L, 0f, 1f, 5200))
        save(root, "1-auto")
        activity.findViewById<View>(R.id.modePro).performClick()
        activity.findViewById<View>(R.id.proShutter).performClick()
        activity.onBusy(true)
        activity.onQueueChanged(2)
        save(root, "2-pro")
        activity.findViewById<View>(R.id.look).performClick()
        save(root, "5-look")
        activity.findViewById<View>(R.id.lookGrain).performClick()
        save(root, "6-grain")
        activity.findViewById<View>(R.id.options).performClick()
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks()
        save(root, "3-settings")
    }

    @Test fun gallery() {
        val activity = Robolectric.buildActivity(GalleryActivity::class.java).setup().get()
        save(activity.window.decorView, "4-gallery-empty")
    }
}
