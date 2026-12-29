package com.acuityframe.app.detail

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import com.acuityframe.app.R
import java.io.File
import java.util.concurrent.Executors

class PhotoReviewActivity : ComponentActivity() {
    private val decoder = Executors.newSingleThreadExecutor()
    private lateinit var overview: PhotoTapView
    private lateinit var detail: ImageView
    private lateinit var panel: View
    private lateinit var instruction: TextView
    private lateinit var clarityButton: Button
    private var clarityEnabled = true
    private lateinit var sizeButton: Button
    private var renderedPhoto: PhotoOverview? = null
    private var closeUp: Pair<PhotoOverview, PhotoPart>? = null
    @Volatile private var partId = 0
    private var temporaryFile: File? = null
    private var reader: PhotoPixels? = null
    @Volatile private var selectionId = 0
    private var selected: PhotoPoint? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_photo_review)
        overview = findViewById(R.id.review_overview)
        detail = findViewById(R.id.review_detail)
        panel = findViewById(R.id.review_panel)
        instruction = findViewById(R.id.review_instruction)
        clarityEnabled = savedInstanceState?.getBoolean(CLARITY_ENABLED, true) ?: true
        clarityButton = findViewById(R.id.review_clarity)
        clarityButton.setOnClickListener {
            clarityEnabled = !clarityEnabled
            showOverview()
        }
        findViewById<View>(R.id.review_back).setOnClickListener { finish() }
        findViewById<View>(R.id.review_close_detail).setOnClickListener {
            selectionId++
            selected = null
            panel.visibility = View.GONE
            instruction.visibility = View.VISIBLE
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.review_root)) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        overview.onPhotoPoint = ::showDetail
        overview.onPart = ::sharpen
        sizeButton = findViewById(R.id.review_size)
        sizeButton.setOnClickListener { if (overview.enlarged() > 1) overview.showAll() else overview.showClose() }
        intent.getStringExtra(NOTE)?.let { instruction.text = "$it\n${getString(R.string.review_instruction)}" }

        val uri = intent.data
        val name = intent.getStringExtra(TEMPORARY_NAME)
        temporaryFile = name?.takeIf { it.matches(Regex("acuity-detail-[0-9-]+\\.jpg")) }
            ?.let { File(detailDirectory(this), it) }
        if (temporaryFile == null && uri == null) {
            instruction.setText(R.string.detail_load_failed)
            return
        }

        val coordinateSource = savedInstanceState ?: intent.extras
        val initial = coordinateSource?.takeIf { it.containsKey(DETAIL_X) && it.containsKey(DETAIL_Y) }?.let {
            PhotoPoint(it.getFloat(DETAIL_X), it.getFloat(DETAIL_Y))
        }
        val file = temporaryFile
        overview.doOnLayout { view ->
            val size = PixelSize(view.width, view.height).fitWithin(PixelSize(2560, 2560))
            decoder.execute {
                try {
                    val source = PhotoPixels {
                        if (file != null) file.inputStream() else checkNotNull(contentResolver.openInputStream(checkNotNull(uri)))
                    }
                    val rendered = source.overview(size)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        reader = source
                        renderedPhoto = rendered
                        overview.closePart = source.closePart
                        sizeButton.visibility = if (source.closePart != null) View.VISIBLE else View.GONE
                        // A wide photo fills the screen only when the screen turns with the phone, even if auto-rotate is off.
                        if (rendered.original.width > rendered.original.height) {
                            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
                        }
                        showOverview()
                        if (initial != null) showDetail(initial)
                    }
                } catch (error: Exception) {
                    Log.w("AcuityCamera", "Could not open photo", error)
                    runOnUiThread { if (!isDestroyed) instruction.setText(R.string.detail_load_failed) }
                }
            }
        }
    }

    private fun showOverview() {
        val photo = renderedPhoto ?: return
        overview.setImageBitmap(if (clarityEnabled) photo.clear else photo.original)
        val close = closeUp
        if (close == null) overview.setSharp(null)
        else overview.setSharp(if (clarityEnabled) close.first.clear else close.first.original, close.second)
        clarityButton.setText(if (clarityEnabled) R.string.review_clarity_on else R.string.review_clarity_off)
        clarityButton.visibility = View.VISIBLE
    }

    /** The overview has only as many pixels as the screen, so an enlarged [part] is read from the file again. */
    private fun sharpen(part: PhotoPart?) {
        sizeButton.setText(if (part == null) R.string.size_life else R.string.review_whole)
        val source = reader ?: return
        if (part == closeUp?.second) return
        val id = ++partId
        val size = PixelSize(overview.width, overview.height)
        decoder.execute {
            if (id != partId) return@execute
            val rendered = runCatching { part?.let { source.overview(size, it) } }
                .onFailure { Log.w("AcuityCamera", "Could not enlarge photo", it) }.getOrNull()
            runOnUiThread {
                if (id != partId || isFinishing || isDestroyed) return@runOnUiThread
                closeUp = if (rendered != null && part != null) rendered to part else null
                showOverview()
            }
        }
    }

    private fun showDetail(point: PhotoPoint) {
        val source = reader ?: return
        val id = ++selectionId
        decoder.execute {
            if (id != selectionId) return@execute
            val result = runCatching { source.detail(point) }
            runOnUiThread {
                if (id != selectionId || isFinishing || isDestroyed) return@runOnUiThread
                result.onSuccess { bitmap ->
                    selected = point
                    detail.setImageBitmap(bitmap)
                    panel.visibility = View.VISIBLE
                    instruction.visibility = View.GONE
                }.onFailure { error ->
                    Log.w("AcuityCamera", "Could not show original detail", error)
                    panel.visibility = View.GONE
                    instruction.setText(R.string.detail_load_failed)
                    instruction.visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(CLARITY_ENABLED, clarityEnabled)
        selected?.let {
            outState.putFloat(DETAIL_X, it.x)
            outState.putFloat(DETAIL_Y, it.y)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        selectionId++
        if (isFinishing) temporaryFile?.let { file -> decoder.execute { file.delete() } }
        decoder.shutdown()
        super.onDestroy()
    }

    internal companion object {
        private const val CLARITY_ENABLED = "clarityEnabled"
        private const val TEMPORARY_NAME = "temporaryDetailName"
        private const val NOTE = "note"
        private const val DETAIL_X = "detailX"
        private const val DETAIL_Y = "detailY"

        fun detailDirectory(context: Context): File = File(context.cacheDir, "photo-detail")

        /** [note] says how the photo was made. */
        fun savedPhoto(context: Context, uri: Uri, note: String? = null): Intent =
            Intent(context, PhotoReviewActivity::class.java).setData(uri).putExtra(NOTE, note)

        fun previewDetail(context: Context, file: File, point: PhotoPoint): Intent =
            Intent(context, PhotoReviewActivity::class.java)
                .putExtra(TEMPORARY_NAME, file.name)
                .putExtra(DETAIL_X, point.x)
                .putExtra(DETAIL_Y, point.y)
    }
}
