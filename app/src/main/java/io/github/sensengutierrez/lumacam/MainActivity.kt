package io.github.sensengutierrez.lumacam

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
    private enum class Panel { NONE, MENU, LUT, PRO, FX, BLUR }
    private enum class Mode(val title: String) { VIDEO("VIDEO"), PHOTO("PHOTO"), PORTRAIT("PORTRAIT") }
    private class Lens(val id: String, val ratio: Float)

    private lateinit var prefs: Prefs
    private lateinit var luts: LutStore
    private lateinit var processor: LutProcessor
    private lateinit var effect: LutEffect
    private val io = Executors.newSingleThreadExecutor()
    private val net = Executors.newSingleThreadExecutor()
    private val previews = Executors.newSingleThreadExecutor()
    private val lutPreviews = HashMap<String, Bitmap>()

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    private var mode = Mode.PHOTO
    private val videoMode get() = mode == Mode.VIDEO
    private var fx = Fx.NONE
    private var developing = 0
    private var held = Surface.ROTATION_0
    private var front = false
    private var lensId: String? = null
    private var backLenses = emptyList<Lens>()
    private var mainFocal = 0f
    private var plan = ZoomPlan(null, 1f, 1f, false)
    private var zoom = 1f
    private var stretch = 1f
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
    private lateinit var info: TextView
    private lateinit var hdrBtn: ImageView
    private lateinit var flashBtn: ImageView
    private lateinit var lutBtn: ImageView
    private lateinit var fxBtn: ImageView
    private lateinit var menuBtn: ImageView
    private lateinit var zoomRow: LinearLayout
    private lateinit var dial: ZoomDial
    private lateinit var zoomControl: ZoomControl
    private lateinit var panelBox: FrameLayout
    private lateinit var modeTabs: Map<Mode, TextView>
    private val tiles = HashMap<String, Tile>()
    private lateinit var shutter: ShutterButton
    private lateinit var flipBtn: ImageView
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
                if (rotation == held) return
                held = rotation
                turnOutputs()
            }
        }
    }

    /** Tells everything that makes pictures how the phone is held. */
    private fun turnOutputs() {
        imageCapture?.targetRotation = held
        videoCapture?.targetRotation = held
        camera?.let { processor.setUpright(it.cameraInfo.getSensorRotationDegrees(held)) }
    }

    override fun onStart() {
        super.onStart()
        rotationListener.enable()
        info.post(readout)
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
        info.removeCallbacks(readout)
        cancelCountdown()
        recording?.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        provider?.unbindAll()
        processor.release()
        io.shutdown()
        net.shutdown()
        previews.shutdownNow()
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
                provider = future.get().also {
                    backLenses = findBackLenses(it)
                    prefs.lensReport = lensReport(it)
                }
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
        mainFocal = base * 43.27f
        // The emulator has no ultrawide, so its test borrows the front camera as one.
        if (BuildConfig.DEBUG && intent.getBooleanExtra("fakewide", false)) return listOf(Lens("1", 0.6f), Lens(mainId, 1f))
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

    /** What the phone shows to apps, for Settings: some phones hide their extra lenses. */
    private fun lensReport(p: ProcessCameraProvider): String = p.availableCameraInfos.joinToString("\n") { info ->
        val id = Camera2CameraInfo.from(info).cameraId
        val side = if (info.lensFacing == CameraSelector.LENS_FACING_FRONT) "front" else "back"
        val mm = fieldFactor(info)?.let { "${(it * 43.27f).roundToInt()} mm" } ?: "unknown lens"
        val z = info.zoomState.value
        "Camera $id: $side, $mm, zoom ${zoomText(z?.minZoomRatio ?: 1f)}-${zoomText(z?.maxZoomRatio ?: 1f)}×"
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
            camera = p.bindToLifecycle(this, selector(), group.build())
        } catch (e: Exception) {
            Log.e(TAG, "bind", e)
            if (lensId != null) {
                // Not usable after all: forget it, so that the dial stops offering it.
                backLenses = backLenses.filter { it.id != lensId }
                lensId = null
                zoom = 1f
                toast("That lens is not available here")
                bind()
                return
            }
            toast("This camera mode is not supported: ${e.message}")
        }
        turnOutputs()
        applyFlash()
        applyFx()
        camera?.let(::readZoomRange)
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

    private fun recipe() = Recipe(
        lut = lut,
        lutStrength = prefs.lutStrength / 100f,
        enhance = prefs.aiEnhance,
        blur = if (mode == Mode.PORTRAIT) prefs.portraitBlur / 100f else null,
        fx = fx,
        zoomOut = prefs.zoomOut / 100f,
        spin = processor.spinNow,
        stretch = stretch,
    )

    private fun takePhoto() {
        saving = true
        shutter.isEnabled = false
        val recipe = recipe()
        val plan = hdrPlan()
        if (plan == null) {
            capture { file, error ->
                flashFrame()
                photoDone()
                if (file != null) develop(listOf(Shot(file)), recipe) else toast("Photo failed: $error")
            }
        } else {
            say("HDR · hold still")
            imageCapture?.flashMode = ImageCapture.FLASH_MODE_OFF
            bracket(plan, 0, ArrayList(), recipe)
        }
    }

    /** Exposure steps for the three HDR shots, or null when a single shot is wanted or the phone cannot do it. */
    private fun hdrPlan(): IntArray? {
        val cam = camera ?: return null
        if (!prefs.hdr || mode != Mode.PHOTO || iso != null || shutterNs != null) return null
        val ev = cam.cameraInfo.exposureState
        if (!ev.isExposureCompensationSupported) return null
        val two = (2f / ev.exposureCompensationStep.toFloat()).roundToInt()
        val now = ev.exposureCompensationIndex
        val lo = (now - two).coerceAtLeast(ev.exposureCompensationRange.lower)
        val hi = (now + two).coerceAtMost(ev.exposureCompensationRange.upper)
        return if (lo < now && hi > now) intArrayOf(now, lo, hi) else null
    }

    private fun bracket(plan: IntArray, at: Int, shots: ArrayList<Shot>, recipe: Recipe) {
        val cam = camera
        fun finish() {
            cam?.cameraControl?.setExposureCompensationIndex(plan[0])
            applyFlash()
            photoDone()
            if (shots.isNotEmpty()) develop(shots, recipe) else {
                say(null)
                toast("HDR photo failed")
            }
        }
        if (cam == null || at == plan.size) {
            finish()
            return
        }
        val step = cam.cameraInfo.exposureState.exposureCompensationStep.toFloat()
        // The future completes once the camera really runs at the new exposure.
        cam.cameraControl.setExposureCompensationIndex(plan[at]).addListener({
            capture { file, error ->
                if (file == null) {
                    Log.w(TAG, "hdr shot: $error")
                    finish()
                } else {
                    flashFrame()
                    shots += Shot(file, (plan[at] - plan[0]) * step)
                    bracket(plan, at + 1, shots, recipe)
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Takes one JPEG into the cache. The answer arrives on the main thread. */
    private fun capture(done: (File?, String?) -> Unit) {
        val ic = imageCapture
        if (ic == null) {
            done(null, "camera is busy")
            return
        }
        val file = File(cacheDir, "shot_${System.nanoTime()}.jpg")
        val meta = ImageCapture.Metadata().apply { isReversedHorizontal = front && prefs.mirrorSelfie }
        val options = ImageCapture.OutputFileOptions.Builder(file).setMetadata(meta).build()
        ic.takePicture(options, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) = done(file, null)
            override fun onError(e: ImageCaptureException) {
                Log.e(TAG, "capture", e)
                file.delete()
                done(null, e.message)
            }
        })
    }

    /** Processes and saves in the background; the next shot can be taken meanwhile. */
    private fun develop(shots: List<Shot>, recipe: Recipe) {
        if (io.isShutdown) return
        val slow = shots.size > 1 || !recipe.plain
        developing++
        if (slow) say("Processing…")
        io.execute {
            val remark = try {
                PhotoSaver.save(applicationContext, shots, recipe)
            } catch (e: Throwable) {
                // Out of memory included: better the plain photo than none.
                Log.e(TAG, "develop", e)
                try {
                    PhotoSaver.publish(applicationContext, shots[0].file)
                    "Saved without effects: ${e.message}"
                } catch (e2: Exception) {
                    "Photo was not saved: ${e2.message}"
                }
            } finally {
                shots.forEach { it.file.delete() }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                developing--
                if (developing == 0 && recording == null) say(null)
                if (remark != null) toast(remark)
                refreshThumb()
            }
        }
    }

    /** Shows a short state over the viewfinder; null hides it. */
    private fun say(text: String?) {
        message.setOnClickListener(null)
        message.isClickable = false
        message.text = text ?: ""
        message.visibility = if (text == null) View.GONE else View.VISIBLE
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
                    val text = String.format(Locale.US, "●  %02d:%02d", s / 60, s % 60)
                    if (message.text.toString() != text) message.text = text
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
        say("●  00:00")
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
        val strip = row()
        fun add(text: String, id: String?, long: (() -> Unit)? = null) {
            val cell = column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                contentDescription = text
                isSelected = prefs.lutId == id
                setOnClickListener {
                    selectLut(id)
                    showPanel(Panel.LUT)
                }
                if (long != null) setOnLongClickListener { long(); true }
            }
            val picture = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xFF1C2128.toInt()) }
                clipToOutline = true
                foreground = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(if (cell.isSelected) 2 else 1), if (cell.isSelected) AMBER else 0x33FFFFFF)
                }
            }
            lutPicture(id, picture)
            cell.addView(picture, LinearLayout.LayoutParams(dp(60), dp(60)))
            cell.addView(label(text, 11f, if (cell.isSelected) AMBER else PAPER).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(72), WRAP).apply { topMargin = dp(4) })
            strip.addView(cell, lp(WRAP, WRAP, margin = dp(3)))
        }
        add("Original", null)
        for (item in lutItems) add(item.name, item.id) { confirmDeleteLut(item) }
        val scroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        }
        box.addView(scroller)
        // Bring the chosen look into view.
        scroller.post {
            val chosen = (0 until strip.childCount).map(strip::getChildAt).firstOrNull { it.isSelected }
            if (chosen != null) scroller.scrollTo(chosen.left + chosen.width / 2 - scroller.width / 2, 0)
        }
        if (prefs.lutId != null) {
            box.addView(sliderRow("Strength", 100, prefs.lutStrength, { "$it%" }) {
                prefs.lutStrength = it
                processor.setStrength(it / 100f)
            })
        }
        box.addView(pill("+ Add LUT") { pickLut.launch(arrayOf("*/*")) },
            lp(WRAP, dp(44)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(6) })
        return box
    }

    /** Paints a small landscape through the LUT, so the strip shows what each look does. */
    private fun lutPicture(id: String?, view: ImageView) {
        val key = id ?: ""
        lutPreviews[key]?.let {
            view.setImageBitmap(it)
            return
        }
        if (previews.isShutdown) return
        previews.execute {
            val bmp = try {
                val pix = SampleScene.draw(96)
                if (id != null) luts.load(id).apply(pix.px, 0, pix.px.size, 1f)
                Bitmap.createBitmap(pix.px, pix.w, pix.h, Bitmap.Config.ARGB_8888)
            } catch (e: Exception) {
                return@execute
            }
            runOnUiThread {
                lutPreviews[key] = bmp
                view.setImageBitmap(bmp)
            }
        }
    }

    // ---------------------------------------------------------------- lens effects and menu

    private fun applyFx() = processor.setFx(fx, prefs.zoomOut / 100f, prefs.spin && fx == Fx.PLANET)

    private fun chooseFx(value: Fx) {
        fx = value
        applyFx()
        camera?.let(::readZoomRange)
        buildZoomRow()
        // Both effects want as much of the scene as the phone can see.
        if (value != Fx.NONE) setZoom(plan.min)
        showPanel(Panel.FX)
    }

    private fun buildFxPanel(): View {
        val box = column()
        val line = row()
        fun add(res: Int, name: String, hint: String, value: Fx) {
            line.addView(Tile(this, res, name) { chooseFx(value) }.apply { show(fx == value, hint) }, lp(0, WRAP, 1f, dp(3)))
        }
        add(R.drawable.ic_grid, "Normal", "no effect", Fx.NONE)
        add(R.drawable.ic_fisheye, "Fisheye", "round view", Fx.FISHEYE)
        add(R.drawable.ic_planet, "Planet", "walk on a world", Fx.PLANET)
        box.addView(line)
        if (fx != Fx.NONE) {
            box.addView(sliderRow("Zoom out", 100, prefs.zoomOut, { if (it == 100) "Full" else "$it%" }) {
                prefs.zoomOut = it
                applyFx()
            })
        }
        if (fx == Fx.PLANET) {
            box.addView(pill(if (prefs.spin) "Spin: on" else "Spin: off") {
                prefs.spin = !prefs.spin
                applyFx()
                showPanel(Panel.FX)
            }.apply { highlight(prefs.spin) }, lp(WRAP, dp(44)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        return box
    }

    private fun buildBlurPanel(): View = column().apply {
        addView(sliderRow("Blur", 100, prefs.portraitBlur, { "$it%" }) { prefs.portraitBlur = it })
        addView(label("AI finds the person. The blur appears in the saved photo.", 12f, MUTED))
    }

    private fun buildMenu(): View {
        val box = column()
        tiles.clear()
        val all = listOf<Triple<String, Int, () -> Unit>>(
            Triple("HDR", R.drawable.ic_hdr) { prefs.hdr = !prefs.hdr; syncUi() },
            Triple("Flash", R.drawable.ic_flash) { nextFlash() },
            Triple("Timer", R.drawable.ic_timer) {
                prefs.timer = when (prefs.timer) { 0 -> 3; 3 -> 10; else -> 0 }
                syncUi()
            },
            Triple("AI Enhance", R.drawable.ic_enhance) { prefs.aiEnhance = !prefs.aiEnhance; syncUi() },
            Triple("LUT", R.drawable.ic_lut) { showPanel(Panel.LUT) },
            Triple("Lens FX", R.drawable.ic_planet) { showPanel(Panel.FX) },
            Triple("Pro", R.drawable.ic_pro) { showPanel(Panel.PRO) },
            Triple("Grid", R.drawable.ic_grid) { prefs.grid = !prefs.grid; syncUi() },
            Triple("4K video", R.drawable.ic_quality) { prefs.uhdVideo = !prefs.uhdVideo; rebindVideo() },
            Triple("Steady", R.drawable.ic_steady) { prefs.stabilize = !prefs.stabilize; rebindVideo() },
            Triple("Mirror", R.drawable.ic_flip) { prefs.mirrorSelfie = !prefs.mirrorSelfie; syncUi() },
            Triple("Settings", R.drawable.ic_settings) {
                if (recording == null) startActivity(Intent(this, SettingsActivity::class.java))
            },
        )
        for (part in all.chunked(4)) {
            val line = row()
            for ((name, res, action) in part) {
                val tile = Tile(this, res, name, action)
                tiles[name] = tile
                line.addView(tile, lp(0, WRAP, 1f, dp(3)))
            }
            box.addView(line)
        }
        return box
    }

    private fun nextFlash() {
        prefs.flash = if (videoMode) (if (prefs.flash == 2) 0 else 2) else (prefs.flash + 1) % 3
        applyFlash()
        syncUi()
    }

    private fun rebindVideo() {
        if (videoMode && recording == null) bind() else syncUi()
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

        // Top: live exposure on the left, quick switches in one glass capsule on the right.
        val top = row().apply { setPadding(dp(18), dp(6), dp(12), dp(6)) }
        info = label("", 13f).apply { typeface = android.graphics.Typeface.MONOSPACE }
        top.addView(info, lp(0, WRAP, 1f))
        val capsule = row().apply {
            background = glass(24)
            setPadding(dp(4), 0, dp(4), 0)
        }
        hdrBtn = icon(R.drawable.ic_hdr, "HDR") { prefs.hdr = !prefs.hdr; syncUi() }
        flashBtn = icon(R.drawable.ic_flash, "Flash") { nextFlash() }
        lutBtn = icon(R.drawable.ic_lut, "LUT looks") { togglePanel(Panel.LUT) }
        fxBtn = icon(R.drawable.ic_planet, "Lens effects") { togglePanel(Panel.FX) }
        menuBtn = icon(R.drawable.ic_menu, "All controls") { togglePanel(Panel.MENU) }
        for (v in listOf(hdrBtn, flashBtn, lutBtn, fxBtn, menuBtn)) capsule.addView(v, lp(dp(46), dp(46)))
        top.addView(capsule, lp(WRAP, WRAP))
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

        // Panels float over the viewfinder, so opening one never shrinks the picture.
        val lower = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        panelBox = FrameLayout(this).apply {
            background = glass(26, 0xE6101317.toInt())
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isClickable = true
            visibility = View.GONE
        }
        zoomRow = row().apply {
            gravity = Gravity.CENTER
            background = glass(26, 0x8C101216.toInt())
        }
        dial = ZoomDial(this)
        zoomControl = ZoomControl(this, zoomRow, dial).apply {
            addView(zoomRow, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(8) })
            addView(dial, FrameLayout.LayoutParams(MATCH, dp(150), Gravity.BOTTOM))
            onZoom = ::setZoom
            zoomNow = { zoom }
        }
        lower.addView(panelBox, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
        lower.addView(zoomControl, lp(MATCH, WRAP))
        stage.addView(lower, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        root.addView(stage, lp(MATCH, 0, 1f))

        shutter = ShutterButton(this).apply { setOnClickListener { onShutter() } }
        root.addView(shutter, LinearLayout.LayoutParams(dp(82), dp(82)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(14)
            bottomMargin = dp(14)
        })

        // Bottom: last photo, modes, switch camera.
        val bottom = row().apply { setPadding(dp(16), 0, dp(16), dp(18)) }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1C2128.toInt()) }
            clipToOutline = true
            contentDescription = "Open gallery"
            setOnClickListener { startActivity(Intent(this@MainActivity, GalleryActivity::class.java)) }
        }
        val modes = row().apply {
            background = glass(26)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        modeTabs = Mode.entries.associateWith { m ->
            label(m.title, 12f).apply {
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                setOnClickListener { setMode(m) }
                modes.addView(this, lp(0, dp(44), 1f))
            }
        }
        flipBtn = icon(R.drawable.ic_flip, "Switch camera") {
            front = !front
            lensId = null
            zoom = 1f
            bind()
        }.apply {
            background = glass(26)
            setPadding(dp(13), dp(13), dp(13), dp(13))
        }
        bottom.addView(thumb, lp(dp(52), dp(52)))
        bottom.addView(modes, LinearLayout.LayoutParams(0, dp(52), 1f).apply { setMargins(dp(12), 0, dp(12), 0) })
        bottom.addView(flipBtn, lp(dp(52), dp(52)))
        root.addView(bottom, lp(MATCH, WRAP))
        setContentView(root)
        setupGestures()
        syncUi()
    }

    /** Refreshes the exposure readout once a second. */
    private val readout = object : Runnable {
        override fun run() {
            info.text = if (camera == null) "" else "ISO $lastIso\n${shutterLabel(lastShutterNs)}"
            info.postDelayed(this, 1000)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                if (camera == null) return false
                setZoom(zoom * d.scaleFactor)
                if (panel == Panel.NONE) zoomControl.peek()
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
                if (a == null || abs(b.x - a.x) < dp(80) || abs(vx) < 2 * abs(vy)) return false
                val next = mode.ordinal + if (vx < 0) 1 else -1
                Mode.entries.getOrNull(next)?.let(::setMode)
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (panel != Panel.NONE) {
                    showPanel(Panel.NONE)
                    return true
                }
                val cam = camera ?: return false
                if (focus != null || fx != Fx.NONE) return false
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

    private fun setMode(next: Mode) {
        if (next == mode || recording != null || saving) return
        cancelCountdown()
        val rebind = (next == Mode.VIDEO) != videoMode
        mode = next
        if (mode == Mode.PORTRAIT && fx != Fx.NONE) {
            fx = Fx.NONE
            applyFx()
        }
        showPanel(if (mode == Mode.PORTRAIT) Panel.BLUR else Panel.NONE)
        if (provider != null && rebind) bind() else syncUi()
    }

    private fun togglePanel(p: Panel) = showPanel(if (panel == p) Panel.NONE else p)

    private fun showPanel(p: Panel) {
        panel = p
        panelBox.removeAllViews()
        tiles.clear()
        when (p) {
            Panel.MENU -> buildMenu()
            Panel.LUT -> buildLutPanel()
            Panel.PRO -> buildProPanel()
            Panel.FX -> buildFxPanel()
            Panel.BLUR -> buildBlurPanel()
            Panel.NONE -> null
        }?.let(panelBox::addView)
        panelBox.visibility = if (p == Panel.NONE) View.GONE else View.VISIBLE
        if (p != Panel.NONE) zoomControl.close()
        syncUi()
    }

    /** Works out what the current camera can do; called whenever the camera or the lens effect changes. */
    private fun readZoomRange(cam: Camera) {
        val state = cam.cameraInfo.zoomState.value
        val wide = if (front) null else backLenses.firstOrNull { it.ratio in 0.3f..0.85f }?.ratio
        // While the ultrawide is in use, the main lens is assumed to reach the dial's end like it does itself.
        val mainMin = if (lensId == null) state?.minZoomRatio ?: 1f else 1f
        val mainMax = if (lensId == null) state?.maxZoomRatio ?: 1f else ZoomPlan.MAX
        plan = ZoomPlan(wide, mainMin, mainMax, canStretch = fx == Fx.NONE)
        dial.stops = plan.stops
        dial.mainFocal = if (front) 0f else mainFocal
        applyZoom()
    }

    private fun setZoom(value: Float) {
        zoom = value
        applyZoom()
    }

    /** Brings lens, digital zoom and wide stretch in line with [zoom]. */
    private fun applyZoom() {
        val cam = camera ?: return
        val step = plan.at(zoom, lockedTo = if (recording != null || saving) lensId != null else null)
        zoom = step.zoom
        val lens = if (step.useWide) backLenses.firstOrNull { it.ratio in 0.3f..0.85f }?.id else null
        if (!front && lens != lensId) {
            lensId = lens
            bind() // comes back here through readZoomRange
            return
        }
        stretch = step.stretch
        processor.setStretch(stretch)
        val state = cam.cameraInfo.zoomState.value
        if (state != null) {
            cam.cameraControl.setZoomRatio(step.cameraRatio.coerceIn(state.minZoomRatio, state.maxZoomRatio))
        }
        dial.zoom = zoom
        updateZoomChips()
    }

    private fun buildZoomRow() {
        zoomRow.removeAllViews()
        if (camera == null) return
        for (stop in plan.stops) {
            val v = pill("") { setZoom(stop) }.apply {
                tag = stop
                minWidth = dp(44)
                setPadding(dp(4), 0, dp(4), 0)
                contentDescription = "Zoom ${zoomText(stop)}×"
                // Long press belongs to the dial.
                isLongClickable = false
            }
            zoomRow.addView(v, lp(dp(46), dp(44), margin = dp(3)))
        }
        updateZoomChips()
    }

    private fun updateZoomChips() {
        val chips = (0 until zoomRow.childCount).map { zoomRow.getChildAt(it) as TextView }
        val active = chips.lastOrNull { (it.tag as Float) <= zoom + 0.01f } ?: chips.firstOrNull()
        for (c in chips) {
            c.highlight(c === active)
            c.text = if (c === active) zoomText(zoom) + "×" else zoomText(c.tag as Float)
            c.background = if (c === active) glass(22, 0x40FFFFFF) else null
            c.setShadowLayer(6f, 0f, 1f, 0x99000000.toInt())
        }
    }

    private fun syncUi() {
        val busy = recording != null
        val photo = mode == Mode.PHOTO
        val flash = prefs.flash
        val flashOn = if (videoMode) flash == 2 else flash != 0
        hdrBtn.highlight(prefs.hdr && photo)
        hdrBtn.isEnabled = photo
        hdrBtn.alpha = if (photo) 1f else 0.35f
        flashBtn.highlight(flashOn)
        lutBtn.highlight(lut != null)
        fxBtn.highlight(fx != Fx.NONE)
        menuBtn.highlight(panel == Panel.MENU)
        overlay.grid = prefs.grid && fx == Fx.NONE
        for ((m, v) in modeTabs) {
            v.setTextColor(if (m == mode) AMBER else PAPER)
            v.isSelected = m == mode
            v.background = if (m == mode) glass(22, 0x33FFFFFF) else null
        }
        fun onOff(b: Boolean) = if (b) "On" else "Off"
        tiles["HDR"]?.show(prefs.hdr && photo, if (photo) onOff(prefs.hdr) else "Photo only", photo)
        tiles["Flash"]?.show(flashOn, if (videoMode) onOff(flash == 2) else arrayOf("Off", "Auto", "On")[flash])
        tiles["Timer"]?.show(prefs.timer > 0, if (prefs.timer > 0) "${prefs.timer} s" else "Off")
        tiles["AI Enhance"]?.show(
            prefs.aiEnhance && !videoMode, if (videoMode) "Photo only" else onOff(prefs.aiEnhance), !videoMode,
        )
        tiles["LUT"]?.show(lut != null, lutItems.firstOrNull { it.id == prefs.lutId }?.name ?: "Original")
        tiles["Lens FX"]?.show(fx != Fx.NONE, fx.name.lowercase().replaceFirstChar(Char::uppercase))
        val manual = iso != null || shutterNs != null || focus != null ||
            whiteBalance != CameraMetadata.CONTROL_AWB_MODE_AUTO
        tiles["Pro"]?.show(manual, if (manual) "Manual" else "Auto")
        tiles["Grid"]?.show(prefs.grid, onOff(prefs.grid))
        tiles["4K video"]?.show(prefs.uhdVideo, onOff(prefs.uhdVideo), !busy)
        tiles["Steady"]?.show(prefs.stabilize, onOff(prefs.stabilize), !busy)
        tiles["Mirror"]?.show(prefs.mirrorSelfie, "Selfie " + onOff(prefs.mirrorSelfie).lowercase())
        tiles["Settings"]?.show(false, "LUT folder", !busy)
        shutter.video = videoMode
        shutter.recording = busy
        shutter.contentDescription = if (!videoMode) "Take photo" else if (busy) "Stop recording" else "Start recording"
        for (v in modeTabs.values + flipBtn) {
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
