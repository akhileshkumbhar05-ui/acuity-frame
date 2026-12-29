package com.acuityframe.app.camera

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraExtensionCharacteristics as Extension
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Size
import android.view.Display
import java.util.Locale
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.tan

/** Pixels covering one degree at the image center, for an output spanning the full sensor width. */
internal fun pixelsPerDegree(focalMm: Float, sensorWidthMm: Float, outputWidth: Int): Double =
    focalMm * tan(PI / 180) * outputWidth / sensorWidthMm

/** Lists what each camera, including hidden physical lenses, offers to third-party apps. */
internal fun cameraReport(context: Context): String {
    val manager = context.getSystemService(CameraManager::class.java)
    val listed = manager.cameraIdList.toList()
    val physical = if (Build.VERSION.SDK_INT >= 28) {
        listed.flatMap { manager.getCameraCharacteristics(it).physicalCameraIds }
    } else {
        emptyList()
    }
    return buildString {
        appendLine(heat(context))
        appendLine()
        appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        appendLine(screenSize(context))
        // Some phones answer for lenses they leave out of the official list.
        val unlisted = (0 until 100).map(Int::toString).filter { id ->
            id !in listed && id !in physical && runCatching { manager.getCameraCharacteristics(id) }.isSuccess
        }
        for (id in (listed + physical + unlisted).distinct()) {
            appendLine()
            try {
                val hidden = when (id) {
                    in listed -> ""
                    in physical -> " (physical lens only)"
                    else -> " (not listed for apps)"
                }
                appendLine("Camera $id$hidden")
                describe(manager.getCameraCharacteristics(id))
                if (id in listed && Build.VERSION.SDK_INT >= 31) {
                    val modes = manager.getCameraExtensionCharacteristics(id).supportedExtensions
                    appendLine("Extensions: ${names(modes.toIntArray(), EXTENSIONS)}")
                }
            } catch (error: Exception) {
                // One unreadable camera should not hide the others.
                appendLine("Unreadable: $error")
            }
        }
    }.trim()
}

internal fun Activity.showReport(title: Int, report: String, extras: AlertDialog.Builder.() -> Unit = {}) {
    AlertDialog.Builder(this)
        .setTitle(title)
        .setMessage(report)
        .setPositiveButton(android.R.string.copy) { _, _ ->
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(title), report))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .apply(extras)
        .show()
}

private fun StringBuilder.describe(camera: C) {
    val facing = when (camera[C.LENS_FACING]) {
        CameraMetadata.LENS_FACING_BACK -> "back"
        CameraMetadata.LENS_FACING_FRONT -> "front"
        else -> "external"
    }
    appendLine("Facing: $facing, hardware level: ${LEVELS[camera[C.INFO_SUPPORTED_HARDWARE_LEVEL]] ?: "unknown"}")

    val focal = camera[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull()
    val sensorWidth = camera[C.SENSOR_INFO_PHYSICAL_SIZE]?.width
    appendLine("Lens: $focal mm, f/${camera[C.LENS_INFO_AVAILABLE_APERTURES]?.firstOrNull()}, sensor width $sensorWidth mm")
    appendLine("Supports: ${names(camera[C.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0), CAPABILITIES)}")
    appendLine("Optical stabilization: ${(camera[C.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION] ?: IntArray(0)).any { it != 0 }}")

    fun sizes(label: String, map: StreamConfigurationMap?) {
        for ((name, format) in FORMATS) {
            val sizes = map?.getOutputSizes(format)?.toList().orEmpty() +
                map?.getHighResolutionOutputSizes(format)?.toList().orEmpty()
            val size = sizes.maxByOrNull { it.width.toLong() * it.height }
            appendLine("$label $name: ${size?.let { describe(it, map!!.getOutputMinFrameDuration(format, it), focal, sensorWidth) } ?: "no"}")
        }
    }
    val array = camera[C.SENSOR_INFO_PIXEL_ARRAY_SIZE]
    appendLine("Sensor pixels reported to apps: $array")
    sizes("Largest", camera[C.SCALER_STREAM_CONFIGURATION_MAP])
    if (Build.VERSION.SDK_INT >= 31) {
        camera[C.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION]?.let { sizes("Full-sensor", it) }
    }
    val vendor = camera.keys.filterNot { it.name.startsWith("android.") }
    appendLine("Maker-specific settings: ${vendor.size}")
    // Names vary by maker, so this matches the usual words for full-resolution sensors.
    for (key in vendor.filter { FULL_RESOLUTION.containsMatchIn(it.name) }) {
        appendLine("  ${key.name} = ${runCatching { plain(camera[key]) }.getOrElse { "unreadable" }}")
    }
}

/** The battery is the only part whose temperature Android shares with every app. */
private fun heat(context: Context): String {
    val tenths = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
    val power = context.getSystemService(PowerManager::class.java)
    return heat(
        tenths,
        if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else null,
        if (Build.VERSION.SDK_INT >= 30) power.getThermalHeadroom(0) else Float.NaN,
    )
}

/** Phones that do not know a value report 0 [tenths] of a degree or NaN [used]. At 1, the phone slows down severely. */
internal fun heat(tenths: Int, status: Int?, used: Float): String = "Heat: " + listOfNotNull(
    if (tenths != 0) "battery %.1f °C".format(Locale.ROOT, tenths / 10f) else "battery unknown",
    status?.let { "slowed down: ${SLOWED.getOrElse(it) { "unknown" }}" },
    if (used.isNaN()) null else "%.0f%% of the severe limit".format(Locale.ROOT, used * 100),
).joinToString()

/** What Android calls its thermal states, from 0. */
private val SLOWED = listOf("no", "lightly", "moderately", "severely", "critically", "emergency", "shutting down")

/** Life size depends on this, and some phones misreport it. */
@Suppress("DEPRECATION") // The replacement needs Android 11.
private fun screenSize(context: Context): String {
    val screen = DisplayMetrics()
    context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(screen)
    val inches = hypot(screen.widthPixels / screen.xdpi, screen.heightPixels / screen.ydpi)
    return "Screen: %.2f inches, %d x %d, %.0f pixels per inch"
        .format(Locale.ROOT, inches, screen.widthPixels, screen.heightPixels, (screen.xdpi + screen.ydpi) / 2)
}

private fun describe(size: Size, frameNanos: Long, focal: Float?, sensorWidth: Float?): String {
    val megapixels = size.width.toLong() * size.height / 1e6
    val rate = if (frameNanos > 0) "up to %.0f fps".format(Locale.ROOT, 1e9 / frameNanos) else "rate unknown"
    val sharpness = if (focal != null && sensorWidth != null && sensorWidth > 0) {
        ", %.0f px/degree".format(Locale.ROOT, pixelsPerDegree(focal, sensorWidth, size.width))
    } else {
        ""
    }
    return "%d x %d (%.1f MP), %s%s".format(Locale.ROOT, size.width, size.height, megapixels, rate, sharpness)
}

private fun names(values: IntArray, known: Map<Int, String>): String =
    values.toList().mapNotNull(known::get).ifEmpty { listOf("none") }.joinToString()

private fun plain(value: Any?): String = when (value) {
    is IntArray -> value.contentToString()
    is ByteArray -> value.contentToString()
    is LongArray -> value.contentToString()
    is FloatArray -> value.contentToString()
    is Array<*> -> value.contentToString()
    else -> value.toString()
}.take(200)

private val FULL_RESOLUTION = Regex("quad|remosaic|full.?size|full.?res|high.?res|max.?res|ultra|50m", RegexOption.IGNORE_CASE)
private val FORMATS = listOf("RAW" to ImageFormat.RAW_SENSOR, "JPEG" to ImageFormat.JPEG, "YUV" to ImageFormat.YUV_420_888)
private val LEVELS = mapOf(
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY to "legacy",
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL to "external",
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED to "limited",
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL to "full",
    CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 to "level 3",
)
private val CAPABILITIES = mapOf(
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW to "RAW",
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE to "burst",
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR to "manual exposure",
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING to "YUV reprocessing",
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA to "multi-lens",
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR to "full-sensor resolution",
)
private val EXTENSIONS = mapOf(
    Extension.EXTENSION_AUTOMATIC to "auto",
    Extension.EXTENSION_BOKEH to "bokeh",
    Extension.EXTENSION_HDR to "HDR",
    Extension.EXTENSION_NIGHT to "night",
)
