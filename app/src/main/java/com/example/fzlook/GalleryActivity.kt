package com.example.fzlook

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.AttributeSet
import android.util.Log
import android.util.LruCache
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatImageView
import androidx.exifinterface.media.ExifInterface
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import java.util.concurrent.Executors

object Photos {
    /** Everything this app has saved, newest first. */
    fun all(context: Context): List<Uri> {
        val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val found = ArrayList<Uri>()
        context.contentResolver.query(
            images, arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} = ?",
            arrayOf("Pictures/FZLook%", "image/jpeg"), "${MediaStore.Images.Media.DATE_ADDED} DESC"
        )?.use { while (it.moveToNext()) found += ContentUris.withAppendedId(images, it.getLong(0)) }
        return found
    }

    /** The RAW file saved with a photo, if there is one. */
    fun rawOf(context: Context, photo: Uri): Uri? {
        val resolver = context.contentResolver
        val name = resolver.query(photo, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return null
        val images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return resolver.query(
            images, arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.DISPLAY_NAME} = ?",
            arrayOf("Pictures/FZLook%", name.substringBeforeLast('.') + ".dng"), null
        )?.use { if (it.moveToFirst()) ContentUris.withAppendedId(images, it.getLong(0)) else null }
    }
}

/** Swipe through photos, pinch to look closer, or switch to a grid of all of them. */
class GalleryActivity : AppCompatActivity() {
    private val pager by lazy { findViewById<ViewPager2>(R.id.pager) }
    private val grid by lazy { findViewById<RecyclerView>(R.id.grid) }
    private val details by lazy { findViewById<TextView>(R.id.details) }
    private val loader = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val thumbnails = LruCache<Uri, Bitmap>(120)
    private var photos = listOf<Uri>()
    private var deleting: Uri? = null

    private val leaveGrid = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showGrid(false)
    }

    private val confirmDelete = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode == RESULT_OK) load()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gallery)
        onBackPressedDispatcher.addCallback(this, leaveGrid)
        pager.adapter = Pages()
        pager.offscreenPageLimit = 1
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) = describe(position)
        })
        grid.layoutManager = GridLayoutManager(this, 3)
        grid.adapter = Tiles()
        findViewById<ImageButton>(R.id.back).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        findViewById<ImageButton>(R.id.toGrid).setOnClickListener { showGrid(grid.visibility != View.VISIBLE) }
        findViewById<ImageButton>(R.id.share).setOnClickListener { share() }
        findViewById<ImageButton>(R.id.delete).setOnClickListener { delete() }
        load()
    }

    override fun onDestroy() {
        loader.shutdownNow()
        super.onDestroy()
    }

    private fun load() = loader.execute {
        val found = Photos.all(this)
        main.post {
            if (isDestroyed) return@post
            val at = pager.currentItem
            photos = found
            pager.adapter?.notifyDataSetChanged()
            grid.adapter?.notifyDataSetChanged()
            findViewById<View>(R.id.empty).visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
            findViewById<View>(R.id.actions).visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
            if (found.isEmpty()) details.text = "" else describe(at.coerceAtMost(found.lastIndex))
        }
    }

    private fun showGrid(show: Boolean) {
        leaveGrid.isEnabled = show
        grid.visibility = if (show) View.VISIBLE else View.GONE
        pager.visibility = if (show) View.INVISIBLE else View.VISIBLE
        findViewById<View>(R.id.actions).visibility = if (show || photos.isEmpty()) View.GONE else View.VISIBLE
        details.visibility = if (show) View.INVISIBLE else View.VISIBLE
        if (show) grid.scrollToPosition(pager.currentItem)
    }

    private fun describe(position: Int) {
        val uri = photos.getOrNull(position) ?: return
        loader.execute {
            val text = try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val exif = ExifInterface(stream)
                    val seconds = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
                    val date = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL).orEmpty()
                    listOfNotNull(
                        date.take(16).replaceFirst(":", "-").replaceFirst(":", "-").ifEmpty { null },
                        if (seconds > 0) Steps.shutterName((seconds * 1e9).toLong()) else null,
                        exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)?.let { "$it mm" }
                    ).joinToString("   ")
                }.orEmpty()
            } catch (e: Exception) {
                Log.w("Gallery", "No details for $uri", e)
                ""
            }
            main.post { if (pager.currentItem == position) details.text = text }
        }
    }

    private fun share() {
        val uri = photos.getOrNull(pager.currentItem) ?: return
        startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null
        ))
    }

    /** Deletes the photo and its RAW file. Android asks for confirmation itself. */
    private fun delete() {
        val uri = photos.getOrNull(pager.currentItem) ?: return
        val request = MediaStore.createDeleteRequest(contentResolver, listOfNotNull(uri, Photos.rawOf(this, uri)))
        confirmDelete.launch(IntentSenderRequest.Builder(request.intentSender).build())
    }

    /** Loads off the main thread, and drops the result if the view has moved on to another photo. */
    private fun ImageView.show(uri: Uri, load: () -> Bitmap, done: (Bitmap) -> Unit = {}) {
        tag = uri
        if (loader.isShutdown) return
        loader.execute {
            val bitmap = try {
                load()
            } catch (e: Exception) {
                Log.w("Gallery", "Could not load $uri", e)
                return@execute
            }
            main.post {
                if (tag == uri) {
                    setImageBitmap(bitmap)
                    done(bitmap)
                }
            }
        }
    }

    private class Holder(view: View) : RecyclerView.ViewHolder(view)

    private inner class Pages : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = photos.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = Holder(ZoomImageView(parent.context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        })

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val view = holder.itemView as ZoomImageView
            val uri = photos[position]
            view.setImageDrawable(null)
            view.contentDescription = "Photo ${position + 1} of ${photos.size}"
            view.onZoomIn = { view.show(uri, { decode(uri, 1) }) }
            view.show(uri, { decode(uri, 2) })
        }

        private fun decode(uri: Uri, shrink: Int) =
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, _, _ ->
                decoder.setTargetSampleSize(shrink)
            }
    }

    private inner class Tiles : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = photos.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int): Holder {
            val size = parent.width / 3
            val gap = (resources.displayMetrics.density * 1.5f).toInt()
            return Holder(ImageView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(size, size)
                scaleType = ImageView.ScaleType.CENTER_CROP
                setPadding(gap, gap, gap, gap)
            })
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val view = holder.itemView as ImageView
            val uri = photos[position]
            view.contentDescription = "Photo ${position + 1} of ${photos.size}"
            view.setOnClickListener {
                pager.setCurrentItem(holder.bindingAdapterPosition, false)
                showGrid(false)
            }
            view.setImageBitmap(thumbnails[uri])
            view.tag = uri
            if (thumbnails[uri] == null) {
                view.show(uri, { contentResolver.loadThumbnail(uri, Size(360, 360), null) }) { thumbnails.put(uri, it) }
            }
        }
    }
}

/** Fits the photo, then zooms with a pinch or double tap. */
class ZoomImageView(context: Context, attrs: AttributeSet? = null) : AppCompatImageView(context, attrs) {
    /** Called once per photo, on the first zoom, to swap in the full-size picture. */
    var onZoomIn: () -> Unit = {}
        set(value) {
            field = value
            asked = false
            zoom = 1f
        }
    private var asked = false
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomBy(d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomBy(if (zoom > 1.05f) 1 / zoom else 3f, e.x, e.y)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (zoom <= 1.01f) return false
            panX -= dx
            panY -= dy
            place()
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    private fun zoomBy(factor: Float, x: Float, y: Float) {
        val next = (zoom * factor).coerceIn(1f, 10f)
        val real = next / zoom
        panX = (x - width / 2f) * (1 - real) + panX * real
        panY = (y - height / 2f) * (1 - real) + panY * real
        zoom = next
        if (zoom > 1.2f && !asked) {
            asked = true
            onZoomIn()
        }
        place()
    }

    private fun place() {
        val d = drawable ?: return
        if (width == 0) return
        val fit = minOf(width / d.intrinsicWidth.toFloat(), height / d.intrinsicHeight.toFloat()) * zoom
        val w = d.intrinsicWidth * fit
        val h = d.intrinsicHeight * fit
        val roomX = maxOf(0f, (w - width) / 2)
        val roomY = maxOf(0f, (h - height) / 2)
        panX = panX.coerceIn(-roomX, roomX)
        panY = panY.coerceIn(-roomY, roomY)
        imageMatrix = Matrix().apply {
            setScale(fit, fit)
            postTranslate((width - w) / 2 + panX, (height - h) / 2 + panY)
        }
    }

    override fun setImageBitmap(bitmap: Bitmap?) {
        super.setImageBitmap(bitmap)
        place()
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        super.onSizeChanged(w, h, oldW, oldH)
        place()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Keep the pager from swiping while the photo is zoomed or being pinched.
        parent?.requestDisallowInterceptTouchEvent(zoom > 1.01f || event.pointerCount > 1)
        pinch.onTouchEvent(event)
        if (!pinch.isInProgress) gestures.onTouchEvent(event)
        return true
    }
}
