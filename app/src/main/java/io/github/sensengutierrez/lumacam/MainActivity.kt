package io.github.sensengutierrez.lumacam

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

@OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity() {
    private enum class Panel { NONE, LUT, PRO }
    private class Lens(val id: String, val ratio: Float)

    private lateinit var prefs: Prefs
    private lateinit var luts: LutStore
    private lateinit var processor: LutProcessor
    private lateinit var effect: LutEffect
    private val io = Executors.newSingleThreadExecutor()
    private val net = Executors.newSingleThreadExecutor()

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private var videoMode = false
    private var front = false
    private var lensId: String? = null
    private var backLenses = emptyList<Lens>()
    private var panel = Panel.NONE
    private var countdown = 0
    private var saving = false
    private var starting = false
    private var boundUhd = false
    private var boundStabilize = false

    private var lut: CubeLut? = null
    private var lutItems = emptyList<LutStore.Item>()

    // Pro controls; null means automatic.
    private var iso: Int? = null
    private var shutterNs: Long? = null
    private var focus: Float? = null
    private var whiteBalance = CameraMetadata.CONTROL_AWB_MODE_AUTO
    @Volatile private var lastIso = 100
    @Volatile private var lastShutterNs = 10_000_000L

    private lateinit var frame: RatioFrame
    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var message: TextView
    private lateinit var big: TextView
    private lateinit var flashBtn: TextView
    private lateinit var timerBtn: TextView
    private lateinit var gridBtn: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var panelBox: FrameLayout
    private lateinit var photoTab: TextView
    private lateinit var videoTab: TextView
    private lateinit var lutBtn: TextView
    private lateinit var proBtn: TextView
    private lateinit var settingsBtn: TextView
    private lateinit var shutter: ShutterButton
    private lateinit var flipBtn: TextView
    private lateinit var thumb: ImageView
    private lateinit var updateBtn: TextView

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasCamera()) startCamera() else showPermissionHelp()
    }
    private val pickLut = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importLut(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        luts = LutStore(this)
        processor = LutProcessor()
        effect = LutEffect(processor) { e ->
            Log.e(TAG, "effect", e)
            runOnUiThread { toast("Live preview error: ${e.message}") }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        processor.setStrength(prefs.lutStrength / 100f)
        refreshLuts()
        if (hasCamera()) startCamera() else askPermissions.launch(
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
        )
        if (prefs.autoUpdateCheck) checkForUpdate()
    }

    private val rotationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN || recording != null) return
                val rotation = when (deg) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                imageCapture?.targetRotation = rotation
                videoCapture?.targetRotation = rotation
            }
        }
    }

    override fun onStart() {
        super.onStart()
        rotationListener.enable()
    }

    override fun onResume() {
        super.onResume()
        refreshLuts() // picks up files dropped into the folder, or a folder changed in Settings
        refreshThumb()
        if (provider != null) {
            val changed = videoMode && (boundUhd != prefs.uhdVideo || boundStabilize != prefs.stabilize)
            if (changed && recording == null) bind()
        } else if (hasCamera()) {
            startCamera()
        }
    }

    override fun onStop() {
        super.onStop()
        rotationListener.disable()
        cancelCountdown()
        recording?.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        provider?.unbindAll()
        processor.release()
        io.shutdown()
        net.shutdown()
    }

    // ---------------------------------------------------------------- camera

    private fun hasCamera() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun showPermissionHelp() {
        message.text = "LumaCam needs the camera permission.\nTap here to allow it in Settings."
        message.visibility = View.VISIBLE
        message.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
            )
        }
    }

    private fun startCamera() {
        if (starting) return
        starting = true
        message.visibility = View.GONE
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            starting = false
            if (isDestroyed) return@addListener
            try {
                provider = future.get().also { backLenses = findBackLenses(it) }
                bind()
            } catch (e: Exception) {
                Log.e(TAG, "camera start", e)
                toast("Camera is not available")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Back cameras the phone shows to apps, with their zoom relative to the default one. */
    private fun findBackLenses(p: ProcessCameraProvider): List<Lens> {
        val main = try {
            p.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
        } catch (e: IllegalArgumentException) {
            return emptyList()
        }
        val mainId = Camera2CameraInfo.from(main).cameraId
        val base = fieldFactor(main) ?: return listOf(Lens(mainId, 1f))
        return p.availableCameraInfos
            .filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
            .mapNotNull { info ->
                val id = Camera2CameraInfo.from(info).cameraId
                val ratio = if (id == mainId) 1f else (fieldFactor(info) ?: return@mapNotNull null) / base
                Lens(id, ratio)
            }
            // Other IDs with the same view (often helper cameras) add nothing.
            .filter { it.id == mainId || abs(it.ratio - 1f) > 0.15f }
            .distinctBy { (it.ratio * 10).roundToInt() }
            .sortedBy { it.ratio }
    }

    private fun fieldFactor(info: CameraInfo): Float? {
        val c = Camera2CameraInfo.from(info)
        val focal = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val size = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (focal == null || size == null) return null
        val diagonal = hypot(size.width, size.height)
        return if (diagonal > 0f) focal / diagonal else null
    }

    private fun selector(): CameraSelector {
        if (front) return CameraSelector.DEFAULT_FRONT_CAMERA
        val id = lensId ?: return CameraSelector.DEFAULT_BACK_CAMERA
        return CameraSelector.Builder()
            .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == id } }
            .build()
    }

    private fun bind() {
        val p = provider ?: return
        resetPro()
        p.unbindAll()
        camera = null
        val ratio = if (videoMode) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val resolution = ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build()
        frame.ratio = if (videoMode) 9f / 16f else 3f / 4f

        val previewBuilder = Preview.Builder().setResolutionSelector(resolution)
        Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                ) {
                    result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastShutterNs = it }
                }
            },
        )
        val pv = previewBuilder.build().also { it.surfaceProvider = previewView.surfaceProvider }
        val group = UseCaseGroup.Builder().addUseCase(pv)
        // The emulator test can switch the effect off to tell its own camera problems from ours.
        if (!(BuildConfig.DEBUG && intent.getBooleanExtra("plain", false))) group.addEffect(effect)
        preview = pv
        imageCapture = null
        videoCapture = null
        if (videoMode) {
            boundUhd = prefs.uhdVideo
            boundStabilize = prefs.stabilize
            val wanted = if (boundUhd) listOf(Quality.UHD, Quality.FHD, Quality.HD) else listOf(Quality.FHD, Quality.HD)
            val recorder = Recorder.Builder()
                .setAspectRatio(AspectRatio.RATIO_16_9)
                .setQualitySelector(
                    QualitySelector.fromOrderedList(wanted, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)),
                ).build()
            val stabilize = boundStabilize && try {
                Recorder.getVideoCapabilities(p.getCameraInfo(selector())).isStabilizationSupported
            } catch (e: IllegalArgumentException) {
                false
            }
            val vc = VideoCapture.Builder(recorder).setVideoStabilizationEnabled(stabilize).build()
            videoCapture = vc
            group.addUseCase(vc)
        } else {
            val ic = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(resolution)
                .setJpegQuality(97)
                .build()
            imageCapture = ic
            group.addUseCase(ic)
        }
        try {
            camera = p.bindToLifecycle(this, selector(), group.build()).also { cam ->
                cam.cameraInfo.zoomState.observe(this) { updateZoomChips(it.zoomRatio) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "bind", e)
            if (lensId != null) {
                lensId = null
                toast("That lens is not available here")
                bind()
                return
            }
            toast("This camera mode is not supported: ${e.message}")
        }
        applyFlash()
        buildZoomRow()
        syncUi()
        if (panel == Panel.PRO) showPanel(Panel.PRO)
    }

    private fun applyFlash() {
        val flash = prefs.flash
        imageCapture?.flashMode = when (flash) {
            1 -> ImageCapture.FLASH_MODE_AUTO
            2 -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        val cam = camera ?: return
        if (cam.cameraInfo.hasFlashUnit()) cam.cameraControl.enableTorch(videoMode && flash == 2)
    }

    // ---------------------------------------------------------------- capture

    private fun onShutter() {
        if (countdown > 0) {
            cancelCountdown()
            return
        }
        if (recording != null) {
            shutter.isEnabled = false
            recording?.stop()
            return
        }
        if (camera == null || saving) return
        if (prefs.lutId != null && lut == null) {
            toast("LUT is still loading")
            return
        }
        if (prefs.timer > 0) {
            countdown = prefs.timer
            tick()
        } else {
            fire()
        }
    }

    private val tickNext = Runnable {
        countdown--
        tick()
    }

    private fun tick() {
        if (countdown <= 0) {
            big.visibility = View.GONE
            fire()
            return
        }
        big.text = countdown.toString()
        big.visibility = View.VISIBLE
        big.postDelayed(tickNext, 1000)
    }

    private fun cancelCountdown() {
        big.removeCallbacks(tickNext)
        countdown = 0
        big.visibility = View.GONE
    }

    private fun fire() = if (videoMode) startRecording() else takePhoto()

    private fun takePhoto() {
        val ic = imageCapture ?: return
        saving = true
        shutter.isEnabled = false
        val file = File(cacheDir, "shot_${System.nanoTime()}.jpg")
        val meta = ImageCapture.Metadata().apply { isReversedHorizontal = front && prefs.mirrorSelfie }
        val options = ImageCapture.OutputFileOptions.Builder(file).setMetadata(meta).build()
        val useLut = lut
        val strength = prefs.lutStrength / 100f
        ic.takePicture(options, io, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                // Already on the io thread. The next shot can be taken while this one is processed.
                runOnUiThread {
                    flashFrame()
                    photoDone()
                }
                try {
                    PhotoSaver.save(applicationContext, file, useLut, strength)
                    runOnUiThread { refreshThumb() }
                } catch (e: Exception) {
                    Log.e(TAG, "save", e)
                    runOnUiThread { toast("Photo was not saved: ${e.message}") }
                } catch (e: OutOfMemoryError) {
                    runOnUiThread { toast("Not enough memory to apply the LUT") }
                } finally {
                    file.delete()
                }
            }

            override fun onError(e: ImageCaptureException) {
                Log.e(TAG, "capture", e)
                file.delete()
                runOnUiThread {
                    photoDone()
                    toast("Photo failed: ${e.message}")
                }
            }
        })
    }

    private fun photoDone() {
        saving = false
        shutter.isEnabled = true
    }

    private fun flashFrame() {
        previewView.animate().cancel()
        previewView.alpha = 0.3f
        previewView.animate().alpha(1f).setDuration(180).start()
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        val vc = videoCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_${PhotoSaver.stamp()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, PhotoSaver.FOLDER)
        }
        val options = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        var pending = vc.output.prepareRecording(this, options)
        if (hasMic()) pending = pending.withAudioEnabled() else toast("Recording without sound (no microphone permission)")
        recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Status -> {
                    val s = event.recordingStats.recordedDurationNanos / 1_000_000_000
                    message.text = String.format(Locale.US, "●  %02d:%02d", s / 60, s % 60)
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    shutter.isEnabled = true
                    message.visibility = View.GONE
                    if (event.hasError() && event.error != VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE) {
                        toast("Video problem (code ${event.error})")
                    }
                    syncUi()
                    refreshThumb()
                }
                else -> Unit
            }
        }
        message.setOnClickListener(null)
        message.isClickable = false
        message.text = "●  00:00"
        message.visibility = View.VISIBLE
        syncUi()
    }

    // ---------------------------------------------------------------- pro controls

    private fun resetPro() {
        iso = null
        shutterNs = null
        focus = null
        whiteBalance = CameraMetadata.CONTROL_AWB_MODE_AUTO
    }

    private fun applyPro() {
        val cam = camera ?: return
        val b = CaptureRequestOptions.Builder()
        if (iso != null || shutterNs != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso ?: lastIso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterNs ?: lastShutterNs)
        }
        focus?.let {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        if (whiteBalance != CameraMetadata.CONTROL_AWB_MODE_AUTO) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, whiteBalance)
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
    }

    private fun buildProPanel(): View {
        val box = column()
        val cam = camera ?: return box.apply { addView(label("Camera is not ready", 13f, MUTED)) }
        val info = Camera2CameraInfo.from(cam.cameraInfo)

        val ev = cam.cameraInfo.exposureState
        if (ev.isExposureCompensationSupported) {
            val lo = ev.exposureCompensationRange.lower
            val step = ev.exposureCompensationStep.toFloat()
            box.addView(sliderRow(
                "Exposure", ev.exposureCompensationRange.upper - lo, ev.exposureCompensationIndex - lo,
                { String.format(Locale.US, "%+.1f EV", (it + lo) * step) },
            ) { cam.cameraControl.setExposureCompensationIndex(it + lo) })
        }
        val manual = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        val isoRange = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        if (manual && isoRange != null && expRange != null) {
            val isos = ISO_STEPS.filter { it in isoRange }
            box.addView(sliderRow("ISO", isos.size, isos.indexOf(iso) + 1, {
                if (it == 0) "Auto" else isos[it - 1].toString()
            }) {
                if (iso == null && shutterNs == null) lastShutterFrozen()
                iso = if (it == 0) null else isos[it - 1]
                applyPro()
            })
            // Long exposures would stall video, so cap them at 1/30 s there.
            val times = SHUTTER_STEPS.filter { it in expRange && (!videoMode || it <= 33_333_333L) }
            box.addView(sliderRow("Shutter", times.size, times.indexOf(shutterNs) + 1, {
                if (it == 0) "Auto" else shutterLabel(times[it - 1])
            }) {
                shutterNs = if (it == 0) null else times[it - 1]
                applyPro()
            })
        }
        val near = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (near > 0f) {
            val at = focus?.let { (it / near * 99).roundToInt() + 1 } ?: 0
            box.addView(sliderRow("Focus", 100, at, {
                when (it) {
                    0 -> "Auto"
                    1 -> "Far ∞"
                    else -> String.format(Locale.US, "%.2f m", 1f / (near * (it - 1) / 99f))
                }
            }) {
                focus = if (it == 0) null else near * (it - 1) / 99f
                applyPro()
            })
        }
        val modes = info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
        val wb = WHITE_BALANCE.filter { it.first in modes }
        if (wb.size > 1) {
            box.addView(sliderRow("White bal.", wb.size - 1, wb.indexOfFirst { it.first == whiteBalance }.coerceAtLeast(0), {
                wb[it].second
            }) {
                whiteBalance = wb[it].first
                applyPro()
            })
        }
        box.addView(pill("Reset all to Auto") {
            resetPro()
            applyPro()
            cam.cameraControl.setExposureCompensationIndex(0)
            panelBox.postDelayed({ if (panel == Panel.PRO) showPanel(Panel.PRO) }, 150)
        }, lp(WRAP, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL })
        return box
    }

    /** When going manual, keep a shutter time that is safe for the preview. */
    private fun lastShutterFrozen() {
        lastShutterNs = lastShutterNs.coerceIn(100_000L, 100_000_000L)
    }

    private fun shutterLabel(ns: Long) =
        if (ns >= 500_000_000L) String.format(Locale.US, "%.1f s", ns / 1e9) else "1/${(1e9 / ns).roundToInt()}"

    // ---------------------------------------------------------------- LUTs

    private fun refreshLuts() {
        if (io.isShutdown) return
        io.execute {
            val items = try {
                luts.list()
            } catch (e: Exception) {
                Log.e(TAG, "lut list", e)
                emptyList()
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val changed = items != lutItems
                lutItems = items
                val wanted = prefs.lutId
                if (wanted != null && items.none { it.id == wanted }) selectLut(null)
                else if (wanted != null && lut == null) selectLut(wanted)
                if (changed && panel == Panel.LUT) showPanel(Panel.LUT)
                syncUi()
            }
        }
    }

    private fun selectLut(id: String?) {
        prefs.lutId = id
        if (id == null) {
            lut = null
            processor.setLut(null)
            syncUi()
            return
        }
        io.execute {
            try {
                val loaded = luts.load(id)
                runOnUiThread {
                    if (prefs.lutId != id) return@runOnUiThread
                    lut = loaded
                    processor.setLut(loaded)
                    syncUi()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (prefs.lutId == id) selectLut(null)
                    toast("Cannot use this LUT: ${e.message}")
                    if (panel == Panel.LUT) showPanel(Panel.LUT)
                }
            }
        }
    }

    private fun importLut(uri: Uri) = io.execute {
        try {
            val id = luts.import(uri)
            runOnUiThread {
                toast("LUT added to ${luts.folderLabel()}")
                refreshLuts()
                selectLut(id)
            }
        } catch (e: Exception) {
            runOnUiThread { toast("LUT was not added: ${e.message}") }
        }
    }

    private fun confirmDeleteLut(item: LutStore.Item) {
        if (item.bundled) {
            toast("Built-in looks cannot be deleted")
            return
        }
        AlertDialog.Builder(this).setTitle("Delete LUT?").setMessage(item.name)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                io.execute {
                    val ok = try {
                        luts.delete(item.id)
                    } catch (e: Exception) {
                        false
                    }
                    runOnUiThread {
                        if (!ok) toast("Could not delete this LUT")
                        refreshLuts()
                    }
                }
            }.show()
    }

    private fun buildLutPanel(): View {
        val box = column()
        val chips = row()
        fun add(text: String, id: String?, long: (() -> Unit)? = null) {
            val v = pill(text) {
                selectLut(id)
                showPanel(Panel.LUT)
            }
            v.highlight(prefs.lutId == id)
            if (long != null) v.setOnLongClickListener { long(); true }
            chips.addView(v, lp(WRAP, WRAP, margin = dp(3)))
        }
        add("Off", null)
        for (item in lutItems) add(item.name, item.id) { confirmDeleteLut(item) }
        chips.addView(pill("+ Add LUT") { pickLut.launch(arrayOf("*/*")) }, lp(WRAP, WRAP, margin = dp(3)))
        val scroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }
        box.addView(scroller)
        // Bring the chosen look into view.
        scroller.post {
            val chosen = (0 until chips.childCount).map(chips::getChildAt).firstOrNull { it.isSelected }
            if (chosen != null) scroller.scrollTo(chosen.left + chosen.width / 2 - scroller.width / 2, 0)
        }
        if (prefs.lutId != null) {
            box.addView(sliderRow("Strength", 100, prefs.lutStrength, { "$it%" }) {
                prefs.lutStrength = it
                processor.setStrength(it / 100f)
            })
        }
        return box
    }

    // ---------------------------------------------------------------- updates

    private fun checkForUpdate() = net.execute {
        try {
            val release = Updater.check() ?: return@execute
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                updateBtn.text = "Update to ${release.version}"
                updateBtn.visibility = View.VISIBLE
                updateBtn.setOnClickListener { UpdateFlow.start(this, net, release) }
            }
        } catch (e: Exception) {
            Log.i(TAG, "update check: ${e.message}") // offline is normal; Settings shows errors
        }
    }

    // ---------------------------------------------------------------- UI

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun buildUi() {
        val root = column().apply {
            setBackgroundColor(INK)
            fitsSystemWindows = true
        }
        val top = row().apply { setPadding(dp(8), dp(4), dp(8), dp(4)) }
        flashBtn = pill("") {
            prefs.flash = if (videoMode) (if (prefs.flash == 2) 0 else 2) else (prefs.flash + 1) % 3
            applyFlash()
            syncUi()
        }
        timerBtn = pill("") {
            prefs.timer = when (prefs.timer) { 0 -> 3; 3 -> 10; else -> 0 }
            syncUi()
        }
        gridBtn = pill("Grid") {
            prefs.grid = !prefs.grid
            syncUi()
        }
        settingsBtn = pill("Settings") { startActivity(Intent(this, SettingsActivity::class.java)) }
        for (v in listOf(flashBtn, timerBtn, gridBtn, settingsBtn)) top.addView(v, lp(0, dp(44), 1f, dp(3)))
        root.addView(top, lp(MATCH, WRAP))

        val stage = FrameLayout(this)
        frame = RatioFrame(this)
        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        overlay = OverlayView(this)
        message = label("", 15f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = glass(18)
            visibility = View.GONE
        }
        big = label("", 96f).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        zoomRow = row().apply { gravity = Gravity.CENTER }
        updateBtn = pill("") {}.apply {
            visibility = View.GONE
            highlight(true)
        }
        frame.addView(previewView, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(big, FrameLayout.LayoutParams(MATCH, MATCH))
        stage.addView(frame, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
        val notes = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        notes.addView(message, lp(WRAP, WRAP, margin = dp(6)))
        notes.addView(updateBtn, lp(WRAP, WRAP, margin = dp(6)))
        stage.addView(notes, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        stage.addView(zoomRow, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = dp(8) })
        root.addView(stage, lp(MATCH, 0, 1f))

        panelBox = FrameLayout(this).apply { setPadding(dp(12), dp(6), dp(12), 0) }
        root.addView(panelBox, lp(MATCH, WRAP))

        val modes = row().apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(6)) }
        lutBtn = pill("LUT") { togglePanel(Panel.LUT) }
        photoTab = pill("Photo") { setVideoMode(false) }
        videoTab = pill("Video") { setVideoMode(true) }
        proBtn = pill("Pro") { togglePanel(Panel.PRO) }
        for (v in listOf(lutBtn, photoTab, videoTab, proBtn)) modes.addView(v, lp(WRAP, dp(44), margin = dp(3)))
        root.addView(modes, lp(MATCH, WRAP))

        val bottom = row().apply { setPadding(dp(20), dp(4), dp(20), dp(16)) }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xFF1C2128.toInt()) }
            clipToOutline = true
            contentDescription = "Open gallery"
            setOnClickListener { startActivity(Intent(this@MainActivity, GalleryActivity::class.java)) }
        }
        shutter = ShutterButton(this).apply {
            setOnClickListener { onShutter() }
        }
        flipBtn = pill("Flip") {
            front = !front
            lensId = null
            bind()
        }
        fun side(v: View, w: Int) = FrameLayout(this).apply {
            addView(v, FrameLayout.LayoutParams(w, dp(56), Gravity.CENTER))
        }
        bottom.addView(side(thumb, dp(56)), lp(0, WRAP, 1f))
        bottom.addView(shutter, lp(dp(76), dp(76)))
        bottom.addView(side(flipBtn, WRAP), lp(0, WRAP, 1f))
        root.addView(bottom, lp(MATCH, WRAP))
        setContentView(root)
        setupGestures()
        syncUi()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return false
                val z = cam.cameraInfo.zoomState.value ?: return false
                cam.cameraControl.setZoomRatio((z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio))
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val cam = camera ?: return false
                if (focus != null) return false
                val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                overlay.showFocus(e.x, e.y)
                return true
            }
        })
        overlay.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            if (!scale.isInProgress) tap.onTouchEvent(e)
            true
        }
    }

    private fun setVideoMode(video: Boolean) {
        if (video == videoMode || recording != null) return
        cancelCountdown()
        videoMode = video
        if (provider != null) bind() else syncUi()
    }

    private fun togglePanel(p: Panel) = showPanel(if (panel == p) Panel.NONE else p)

    private fun showPanel(p: Panel) {
        panel = p
        panelBox.removeAllViews()
        when (p) {
            Panel.LUT -> panelBox.addView(buildLutPanel())
            Panel.PRO -> panelBox.addView(buildProPanel())
            Panel.NONE -> Unit
        }
        syncUi()
    }

    private fun buildZoomRow() {
        zoomRow.removeAllViews()
        val cam = camera ?: return
        val max = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f
        val min = cam.cameraInfo.zoomState.value?.minZoomRatio ?: 1f
        val base = if (front) 1f else backLenses.firstOrNull { it.id == lensId }?.ratio ?: 1f
        // Other lenses first, then digital steps on the main one.
        if (!front) for (l in backLenses) if (l.ratio < 0.85f) zoomChip(l.ratio, l.ratio, l.id, 1f)
        if (lensId == null && min < 0.95f) zoomChip(min, min, null, min)
        for (z in floatArrayOf(1f, 2f, 5f)) {
            if (lensId != null || z <= max) zoomChip(z, z, null, z)
        }
        updateZoomChips((cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f), base)
    }

    private fun zoomChip(tag: Float, shown: Float, lens: String?, ratio: Float) {
        val v = pill(zoomText(shown)) {
            if (recording != null && lens != lensId) return@pill
            if (lens != lensId && !front) {
                lensId = lens
                bind()
            }
            camera?.cameraControl?.setZoomRatio(ratio)
        }
        v.tag = tag
        zoomRow.addView(v, lp(WRAP, dp(44), margin = dp(3)))
    }

    private fun zoomText(z: Float) =
        if (abs(z - z.roundToInt()) < 0.05f) "${z.roundToInt()}×" else String.format(Locale.US, "%.1f×", z)

    private fun updateZoomChips(
        ratio: Float, base: Float = if (front) 1f else backLenses.firstOrNull { it.id == lensId }?.ratio ?: 1f,
    ) {
        val now = ratio * base
        val chips = (0 until zoomRow.childCount).map { zoomRow.getChildAt(it) as TextView }
        val active = chips.lastOrNull { (it.tag as Float) <= now + 0.01f } ?: chips.firstOrNull()
        for (c in chips) {
            c.highlight(c === active)
            c.text = zoomText(if (c === active) now else c.tag as Float)
        }
    }

    private fun syncUi() {
        val busy = recording != null
        val flash = prefs.flash
        flashBtn.text = if (videoMode) (if (flash == 2) "Light on" else "Light off")
        else arrayOf("Flash off", "Flash auto", "Flash on")[flash]
        flashBtn.highlight(if (videoMode) flash == 2 else flash != 0)
        timerBtn.text = if (prefs.timer == 0) "Timer off" else "Timer ${prefs.timer}s"
        timerBtn.highlight(prefs.timer != 0)
        gridBtn.highlight(prefs.grid)
        overlay.grid = prefs.grid
        photoTab.highlight(!videoMode)
        videoTab.highlight(videoMode)
        lutBtn.text = if (lut == null) "LUT" else "LUT on"
        lutBtn.highlight(lut != null)
        proBtn.highlight(panel == Panel.PRO)
        shutter.video = videoMode
        shutter.recording = busy
        shutter.contentDescription = if (!videoMode) "Take photo" else if (busy) "Stop recording" else "Start recording"
        for (v in listOf(photoTab, videoTab, flipBtn, settingsBtn, timerBtn)) {
            v.isEnabled = !busy
            v.alpha = if (busy) 0.35f else 1f
        }
        thumb.isEnabled = !busy
    }

    private fun refreshThumb() {
        if (io.isShutdown) return
        io.execute {
            val bmp = try {
                MediaRepo.latest(this)?.let { contentResolver.loadThumbnail(it.uri, Size(256, 256), null) }
            } catch (e: Exception) {
                null
            }
            runOnUiThread { if (!isDestroyed) thumb.setImageBitmap(bmp) }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0 && shutter.isEnabled) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        private const val TAG = "LumaCam"
        private val ISO_STEPS = listOf(
            50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000,
            5000, 6400, 8000, 10000, 12800,
        )
        private val SHUTTER_STEPS =
            listOf(8000, 4000, 2000, 1000, 500, 250, 125, 100, 60, 50, 30, 25, 15, 8, 4, 2).map { 1_000_000_000L / it } +
                listOf(1_000_000_000L, 2_000_000_000L, 4_000_000_000L, 8_000_000_000L, 15_000_000_000L)
        private val WHITE_BALANCE = listOf(
            CameraMetadata.CONTROL_AWB_MODE_AUTO to "Auto",
            CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "Tungsten",
            CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "Fluoresc.",
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "Daylight",
            CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy",
            CameraMetadata.CONTROL_AWB_MODE_SHADE to "Shade",
        )
    }
}
