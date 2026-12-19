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
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.Rational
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
import android.widget.ScrollView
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
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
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
    private enum class Panel { NONE, MENU, LUT, PRO, FX, BLUR, STYLE, ART }

    /** Modes with the same [kind] run on the same camera setup, so switching between them is instant. */
    private enum class Mode(val title: String, val kind: Int) {
        LAPSE("TIME-LAPSE", 1), SLOW("SLO-MO", 3), CINEMATIC("CINEMATIC", 2), VIDEO("VIDEO", 1),
        PHOTO("PHOTO", 0), PORTRAIT("PORTRAIT", 0), PRODUCT("PRODUCT", 0), MACRO("MACRO", 0), NIGHT("NIGHT", 0), PANO("PANORAMA", 0), WORLD("WORLD", 0);

        val video get() = kind != 0
        /** Made by turning on the spot. */
        val turns get() = this == WORLD || this == PANO
        val cuts get() = this == PORTRAIT || this == PRODUCT
        val blurs get() = cuts || this == CINEMATIC
    }

    /** [parent] is set when the phone only offers this lens as a part of another camera. */
    private class Lens(val id: String, val ratio: Float, val parent: String? = null)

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
    private val videoMode get() = mode.video
    private var picked = false
    private var spotX = 0.5f
    private var spotY = 0.45f
    private var world: WorldShot? = null
    private var worldFlat = false
    private var slowRates = emptyList<Int>()
    private var slow: SlowCamera? = null
    private var slowReady = false
    private var slowRolling = false
    private var slowSince = 0L
    private var slowWide = false
    private val attitude by lazy { Attitude(this) }
    private var slowMin = 1f
    private val macroBad = HashSet<String>()
    private var lapsing = false
    private val rolling get() = recording != null || slowRolling || lapsing
    private var boundShape = 0f
    private var zoomNow = 1f
    private var shapesOpen = false

    /** Cut video out of the other kind of picture (4:3 or 16:9) because the camera refused the natural one. */
    private var swapVideo = false
    private var swapTried = false
    @Volatile private var framesSeen = 0
    private var fx = Fx.NONE

    /** Drawn over each photo after it is taken. */
    private var art = Art.NONE

    private fun artFits() = !mode.video && !mode.turns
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
    @Volatile private var mainFocus = 0f
    @Volatile private var mainFocusAt = 0L
    @Volatile private var lastShutterNs = 10_000_000L

    private lateinit var root: FrameLayout
    private lateinit var stage: FrameLayout
    private lateinit var frame: FrameLayout
    private lateinit var slowView: android.view.TextureView
    private lateinit var shapeBox: LinearLayout
    private lateinit var shapeRow: LinearLayout
    private lateinit var lower: LinearLayout
    private lateinit var bottomRow: LinearLayout
    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var message: TextView
    private lateinit var big: TextView
    private lateinit var info: TextView
    private lateinit var hdrBtn: ImageView
    private lateinit var flashBtn: ImageView
    private lateinit var lutBtn: ImageView
    private lateinit var fxBtn: ImageView
    private lateinit var liveBtn: ImageView
    private lateinit var smartBtn: TextView
    private lateinit var notes: LinearLayout
    private lateinit var guide: TurnGuide
    private lateinit var voice: Voice
    private lateinit var voiceBtn: TextView
    private lateinit var firstBtn: TextView
    private val tilt by lazy { Tilt(this) { showLevel() } }
    private lateinit var optionRow: LinearLayout
    private lateinit var modeScroll: HorizontalScrollView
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
    private var worldSince = 0L
    private var worldPressed = 0L
    /** The Looks panel shows film texture and Add look only when asked. */
    private var lutMore = false

    /** Opens the selfie as soon as WORLD is chosen, so that the turn follows right after it. */
    private fun selfieNow() {
        if (mode != Mode.WORLD || !prefs.selfieFirst || figure != null || guide.auto || world != null || rolling) return
        if (developing > 0) return toast("Still working on the last photo")
        firstMe.launch(Intent(this, MeActivity::class.java).putExtra("first", true))
    }

    /** The person who goes into the next world. */
    private var figure: Figure? = null
    private val firstMe = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data ?: return@registerForActivityResult
        if (mode != Mode.WORLD) return@registerForActivityResult
        figure = if (data.getBooleanExtra("figure", false)) Figure.latest else null
        Figure.latest = null
        guide.auto = true
        voice.tell("Now the world. Hold the phone upright.")
    }
    private val pickLut = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importLut(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Ai.pretend = BuildConfig.DEBUG && intent.getBooleanExtra("oval", false)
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
        if (!BuildConfig.DEBUG && !Origin.genuine(this)) AlertDialog.Builder(this)
            .setTitle("Not the original LumaCam")
            .setMessage("This copy was changed and released by someone else. The original is made by ${Origin.MAKER}.")
            .setNegativeButton("Close", null)
            .setPositiveButton("Get the original") { _, _ -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Updater.SITE))) }
            .show()
    }

    private val rotationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN || rolling) return
                val rotation = when (deg) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (rotation == held) return
                // Looking down at a table, the sensors cannot tell which way is up, and a guess turns the photo on its side.
                if (abs(tilt.down) > 50 && rotation != Surface.ROTATION_0) return
                held = rotation
                turnOutputs()
            }
        }
    }

    /** Tells everything that makes pictures how the phone is held. */
    private fun turnOutputs() {
        val held = if (mode.turns) Surface.ROTATION_0 else held
        imageCapture?.targetRotation = held
        videoCapture?.targetRotation = held
        camera?.let { processor.setUpright(it.cameraInfo.getSensorRotationDegrees(held)) }
        applyDof()
        applySteady()
    }

    override fun onStart() {
        super.onStart()
        rotationListener.enable()
        tilt.start()
        applyLive()
        if (camera != null) applySteady()
        info.post(readout)
        info.postDelayed(lensWatch, 1500)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // During a turn, Back stops it instead of leaving the app.
        if (world != null) {
            endWorld(keep = false)
            hint("World stopped", 2000)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        refreshLuts() // picks up files dropped into the folder, or a folder changed in Settings
        refreshThumb()
        syncUi()
        if (provider != null) {
            val changed = videoMode && (boundUhd != prefs.uhdVideo || boundStabilize != prefs.stabilize)
            if ((changed || (mode == Mode.SLOW && slow == null)) && !rolling) bind()
        } else if (hasCamera()) {
            startCamera()
        }
    }

    override fun onStop() {
        super.onStop()
        rotationListener.disable()
        tilt.stop()
        voice.hush()
        processor.setLive(null)
        attitude.stop()
        info.removeCallbacks(readout)
        info.removeCallbacks(lensWatch)
        lensMoves.stop()
        lastLooks.fill(null)
        cancelCountdown()
        recording?.stop()
        if (lapsing) processor.stopLapse()
        if (world != null) endWorld(keep = false)
        if (slow != null) {
            stopSlow()
            message.removeCallbacks(slowClock)
            say(null)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        provider?.unbindAll()
        voice.close()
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
        HiddenLens.install(applicationContext, if (BuildConfig.DEBUG && intent.getBooleanExtra("fakewide", false)) "1" else null)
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
        val own = p.availableCameraInfos
            .filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
            .mapNotNull { info ->
                val id = Camera2CameraInfo.from(info).cameraId
                val ratio = if (id == mainId) 1f else (fieldFactor(info) ?: return@mapNotNull null) / base
                Lens(id, ratio)
            }
        // Some phones list one back camera that is really several lenses in one.
        val inside = partsOf(mainId).filter { id -> own.none { it.id == id } }
            .mapNotNull { id -> traits(id)?.let(::fieldFactor)?.let { Lens(id, it / base, mainId) } }
            .filter { it.ratio < 0.85f }
        return (own + inside)
            // Other IDs with the same view (often helper cameras) add nothing.
            .filter { it.id == mainId || abs(it.ratio - 1f) > 0.15f }
            .distinctBy { (it.ratio * 10).roundToInt() }
            .sortedBy { it.ratio }
    }

    /** What the phone shows to apps, for Settings: some phones hide their extra lenses. */
    private fun lensReport(p: ProcessCameraProvider): String {
        val listed = p.availableCameraInfos.joinToString("\n", transform = ::describe)
        val known = p.availableCameraInfos.map { Camera2CameraInfo.from(it).cameraId }
        val parts = known.flatMap(::partsOf).distinct()
        // Lenses the maker keeps out of the official list sometimes still answer by number.
        val hidden = (0..130).map(Int::toString).filter { it !in known && it !in parts && traits(it) != null }
        fun more(title: String, ids: List<String>) = if (ids.isEmpty()) "" else "\n$title: " + ids.joinToString { id ->
            val c = traits(id)
            val side = if (c?.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT) " front" else ""
            "$id (${c?.let(::fieldFactor)?.let { "${(it * 43.27f).roundToInt()} mm" } ?: "?"}$side)"
        }
        val fast = (listOf("0") + (known + hidden).filter { it != "0" && it != "1" }).distinct()
            .joinToString("\n") { "Slow motion, " + SlowCamera.describe(this, it) }
        return listed + more("Inside other cameras", parts) + more("Not listed by the phone", hidden) + "\n" + fast
    }

    private val cameras by lazy { getSystemService(CameraManager::class.java) }

    private fun traits(id: String): CameraCharacteristics? = try {
        cameras.getCameraCharacteristics(id)
    } catch (e: Exception) {
        null
    }

    private fun partsOf(id: String): List<String> = traits(id)?.physicalCameraIds?.toList() ?: emptyList()

    private fun describe(info: CameraInfo): String {
        val id = Camera2CameraInfo.from(info).cameraId
        val side = if (info.lensFacing == CameraSelector.LENS_FACING_FRONT) "front" else "back"
        val mm = fieldFactor(info)?.let { "${(it * 43.27f).roundToInt()} mm" } ?: "unknown lens"
        val z = info.zoomState.value
        return "Camera $id: $side, $mm, zoom ${zoomText(z?.minZoomRatio ?: 1f)}-${zoomText(z?.maxZoomRatio ?: 1f)}×"
    }

    private fun fieldFactor(info: CameraInfo): Float? {
        val c = Camera2CameraInfo.from(info)
        val focal = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val size = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        return fieldFactor(focal, size)
    }

    private fun fieldFactor(c: CameraCharacteristics) = fieldFactor(
        c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull(),
        c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
    )

    private fun fieldFactor(focal: Float?, size: android.util.SizeF?): Float? {
        if (focal == null || size == null) return null
        val diagonal = hypot(size.width, size.height)
        return if (diagonal > 0f) focal / diagonal else null
    }

    private fun selector(): CameraSelector {
        if (front) return CameraSelector.DEFAULT_FRONT_CAMERA
        val lens = lensId ?: return CameraSelector.DEFAULT_BACK_CAMERA
        val parent = backLenses.firstOrNull { it.id == lens }?.parent
        val id = parent ?: lens
        return CameraSelector.Builder()
            .apply { if (parent != null) setPhysicalCameraId(lens) }
            .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == id } }
            .build()
    }

    /** The lens did not deliver: forget it, so that the dial stops offering it. */
    private fun dropLens() {
        if (mode == Mode.MACRO) {
            lensId?.let(macroBad::add)
            prefs.macroLens = ""
        }
        prefs.lensReport += "\nLens $lensId did not open (${camera?.cameraInfo?.cameraState?.value})"
        backLenses = backLenses.filter { it.id != lensId }
        lensId = null
        zoom = 1f
        toast("That lens is not available here")
        bind()
    }

    /** A lens inside another camera can fail without any error, just by sending no pictures. */
    private val lensCheck = Runnable {
        if (lensId != null && framesSeen == 0 && !rolling && !isDestroyed) {
            // Just after another camera (the selfie) had the hardware, a lens can be slow to start: one more try.
            if (!lensRetried) {
                lensRetried = true
                bind()
            } else dropLens()
        }
    }
    private var lensRetried = false

    private fun bind() {
        val p = provider ?: return
        resetPro()
        stopSlow()
        p.unbindAll()
        camera = null
        framesSeen = 0
        info.removeCallbacks(lensCheck)
        if (lensId != null) info.postDelayed(lensCheck, if (lensRetried) 6000 else 5000)
        boundShape = shape()
        // Square and 4:3 video come from the taller picture, unless this camera cannot film it.
        val tallVideo = videoMode && (boundShape > 0.6f) != swapVideo
        val ratio = if (videoMode && !tallVideo) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val resolution = ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build()
        placeFrame()
        previewView.visibility = if (mode == Mode.SLOW) View.INVISIBLE else View.VISIBLE
        if (mode == Mode.SLOW) {
            imageCapture = null
            videoCapture = null
            preview = null
            startSlow()
            return
        }

        val previewBuilder = Preview.Builder().setResolutionSelector(resolution)
        Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                ) {
                    framesSeen++
                    result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
                    // How near the main lens is focused (in 1/metres), to warn when the 0.5x lens would blur it.
                    if (lensId == null) result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { mainFocus = it; mainFocusAt = android.os.SystemClock.elapsedRealtime() }
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastShutterNs = it }
                }
            },
        )
        if (videoMode && prefs.steady > 0 && !front && attitude.available) {
            Camera2Interop.Extender(previewBuilder).setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        val pv = previewBuilder.build().also { it.surfaceProvider = previewView.surfaceProvider }
        val group = UseCaseGroup.Builder().addUseCase(pv)
        // The emulator test can switch the effect off to tell its own camera problems from ours.
        if (!(BuildConfig.DEBUG && intent.getBooleanExtra("plain", false))) group.addEffect(effect)
        preview = pv
        // One crop for the viewfinder, photos and video alike.
        if (abs(boundShape - (if (videoMode && !tallVideo) 9f / 16f else 3f / 4f)) > 0.01f) {
            group.setViewPort(
                ViewPort.Builder(Rational((boundShape * 3000).roundToInt(), 3000), Surface.ROTATION_0).build(),
            )
        }
        imageCapture = null
        videoCapture = null
        if (videoMode) {
            boundUhd = prefs.uhdVideo
            boundStabilize = prefs.stabilize
            val wanted = if (boundUhd) listOf(Quality.UHD, Quality.FHD, Quality.HD) else listOf(Quality.FHD, Quality.HD)
            val recorder = Recorder.Builder()
                .setAspectRatio(if (tallVideo) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9)
                .setQualitySelector(
                    QualitySelector.fromOrderedList(wanted, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)),
                ).build()
            // Our own steadying and the phone's would fight; the front camera is left to the phone.
            val stabilize = boundStabilize && (front || !attitude.available) && try {
                Recorder.getVideoCapabilities(p.getCameraInfo(selector())).isStabilizationSupported
            } catch (e: IllegalArgumentException) {
                false
            }
            val vc = VideoCapture.Builder(recorder).setVideoStabilizationEnabled(stabilize)
                // The AI's outline is found in the mirrored preview, so the video has to match it.
                .setMirrorMode(if (mode == Mode.CINEMATIC) MirrorMode.MIRROR_MODE_ON_FRONT_ONLY else MirrorMode.MIRROR_MODE_OFF)
                .build()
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
                dropLens()
                return
            }
            if (videoMode && !swapTried) {
                swapTried = true
                swapVideo = !swapVideo
                bind()
                swapTried = false
                return
            }
            toast("This camera mode is not supported: ${e.message}")
        }
        bound()
    }

    /** What each camera offered when it last answered; right after a camera crash it may not answer at all. */
    private val slowSeen = HashMap<String, List<SlowCamera.Speed>>()

    private fun speedsOf(id: String): List<SlowCamera.Speed> {
        val found = SlowCamera.speeds(this, id, BuildConfig.DEBUG)
        if (found.isNotEmpty()) slowSeen[id] = found
        return (slowSeen[id] ?: emptyList()).filter { !SlowCamera.refused(this, it) }
    }

    private fun slowSpeeds(): List<SlowCamera.Speed> {
        val main = try {
            provider?.getCameraInfo(if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA)
                ?.let { Camera2CameraInfo.from(it).cameraId }
        } catch (e: IllegalArgumentException) {
            null
        } ?: return emptyList()
        val own = speedsOf(main)
        if (own.isNotEmpty() || front) return own
        // Some phones put the fast mode of the main lens on a number of its own.
        return (2..9).map(Int::toString).filter { id ->
            val c = traits(id)
            id != main && c?.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK &&
                mainFocal > 0 && abs((fieldFactor(c) ?: 0f) * 43.27f / mainFocal - 1) < 0.1f
        }.map(::speedsOf).firstOrNull { it.isNotEmpty() } ?: emptyList()
    }

    private fun startSlow() {
        val wide = if (front) null else backLenses.firstOrNull { it.ratio in 0.3f..0.85f && it.parent == null }?.id
        val wideSpeeds = wide?.let(::speedsOf) ?: emptyList()
        slowMin = if (wideSpeeds.isEmpty()) 1f else ZoomPlan.WIDEST
        slowWide = slowMin < 1f && zoom < 0.995f
        val speeds = if (slowWide) wideSpeeds else slowSpeeds()
        slowRates = speeds.map { it.fps }
        lensId = null
        plan = ZoomPlan(if (slowMin < 1f) 0.6f else null, 1f, ZoomPlan.MAX, canStretch = true)
        dial.stops = plan.stops
        zoom = zoom.coerceAtLeast(slowMin)
        val speed = speeds.minByOrNull { abs(it.fps - prefs.slowFps) }
        if (speed == null) {
            say("This camera has no slow motion that works here.\nPlease send the lens info from Settings.")
            buildOptions()
            syncUi()
            return
        }
        slowView.visibility = View.VISIBLE
        slowReady = false
        say("Starting…")
        slow = SlowCamera(this, slowView, speed,
            onReady = {
                slowReady = true
                say(null)
                applyFlash()
                setZoom(zoom)
                syncUi()
            },
            onFail = { why ->
                prefs.lensReport += "\nSlow motion view on camera ${speed.camera}: $why"
                slowReady = false
                say("The camera does not answer. Close LumaCam and open it again, or restart the phone.")
                syncUi()
            },
            onRefused = { why ->
                prefs.lensReport += "\nSlow motion ${speed.fps}@${speed.size.height}p on camera ${speed.camera}: $why"
                SlowCamera.refuse(this, speed)
                slowRolling = false
                slowReady = false
                val next = slowSpeeds().minByOrNull { abs(it.fps - speed.fps) }
                if (next != null) prefs.slowFps = next.fps
                toast(if (next?.fps == speed.fps) "The camera stumbled at ${speed.fps} fps ($why). Please press again." else if (next == null) "This camera refuses slow motion" else "${speed.fps} fps is refused by this phone ($why). Switched to ${next.fps} fps, press again.")
                bind()
            },
            onLight = { i, s ->
                lastIso = i
                lastShutterNs = s
            },
        ).also { it.open() }
        buildZoomRow()
        buildOptions()
        syncUi()
    }

    private fun stopSlow() {
        slow?.close()
        slow = null
        slowReady = false
        slowRolling = false
        slowView.visibility = View.GONE
        shutter.isEnabled = true
    }

    private var lapseSince = 0L

    /** How long it has run, and how long the video is by now. */
    private val lapseClock = object : Runnable {
        override fun run() {
            if (!lapsing) return
            val s = (android.os.SystemClock.elapsedRealtime() - lapseSince) / 1000f
            val speed = prefs.lapseSpeed
            val more = if (s / speed < 3) "  ·  good from ${clock(3 * speed)}" else ""
            say(String.format(Locale.US, "●  %s  →  %.1f s video%s", clock(s.toInt()), s / speed, more))
            message.postDelayed(this, 1000)
        }
    }

    private fun clock(s: Int) = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)

    private fun lapseHint() {
        val speed = prefs.lapseSpeed
        val made = 60f / speed
        hint(String.format(Locale.US, if (made % 1 == 0f) "1 minute becomes %.0f s" else "1 minute becomes %.1f s", made) + if (speed >= 15) " · best on a stand" else "", 3500)
    }

    private val slowClock = object : Runnable {
        override fun run() {
            if (!slowRolling) return
            val s = (android.os.SystemClock.elapsedRealtime() - slowSince) / 1000
            say(String.format(Locale.US, "●  %02d:%02d  ·  slow", s / 60, s % 60))
            message.postDelayed(this, 1000)
        }
    }

    private fun recordSlow() {
        val cam = slow ?: return
        slowRolling = true
        shutter.isEnabled = false
        say("Starting slow motion…")
        syncUi()
        cam.record(held) { error ->
            shutter.isEnabled = true
            slowSince = android.os.SystemClock.elapsedRealtime()
            if (error != null) {
                slowRolling = false
                say(null)
                toast("Slow motion failed: $error")
                syncUi()
            } else {
                slowClock.run()
            }
        }
    }

    private fun endSlow() {
        shutter.isEnabled = false
        slow?.stopRecording { saved ->
            slowRolling = false
            shutter.isEnabled = true
            say(null)
            if (!saved) toast("Too short, nothing was saved")
            syncUi()
            refreshThumb()
        }
    }

    /** The hidden ultrawide, if this phone has one. */
    private fun wideLens() = if (front) null else backLenses.firstOrNull { it.ratio in 0.3f..0.85f }

    /** What the picture needs when it comes from a lens that the phone itself leaves uncorrected. */
    private fun lensFix(): LensFix? {
        if (front || lensId == null || lensId != wideLens()?.id || lensId !in HiddenLens.ids) return null
        val g = prefs.lensGain ?: return LensFix()
        return LensFix(g[0], g[1], g[2])
    }

    private class Look(val wide: Boolean, val shape: Float, val rgb: FloatArray, val turned: FloatArray?, val at: Long)

    /** The latest look through each lens: [0] main, [1] ultrawide. */
    private val lastLooks = arrayOfNulls<Look>(2)
    private val lensMoves by lazy { Attitude(this) }

    /**
     * Learns how the ultrawide's colours differ from the main lens: right after the person changes between the two, both
     * have seen nearly the same view. Every look in the first seconds after a change refines it, so the camera's own
     * white balance has time to settle, and the newest light counts most.
     */
    private val lensWatch = object : Runnable {
        override fun run() {
            info.postDelayed(this, 500)
            val wide = wideLens() ?: return
            val onWide = lensId == wide.id
            if (camera == null || rolling || saving || world != null || mode == Mode.SLOW || mode == Mode.MACRO) return
            if (wide.id !in HiddenLens.ids || (!onWide && lensId != null) || zoomNow > 1.03f || framesSeen < 12) return
            lensMoves.start()
            val s = boundShape
            processor.measure(if (onWide) wide.ratio else 1f) { rgb ->
                val now = android.os.SystemClock.elapsedRealtimeNanos()
                val look = Look(onWide, s, rgb, lensMoves.at(now - 60_000_000L), now)
                runOnUiThread { compare(look) }
            }
        }
    }

    private fun compare(look: Look) {
        val other = lastLooks[if (look.wide) 0 else 1]
        // The other lens's look is kept only from before the change, so it may be up to a few seconds old.
        if (other == null || look.at - other.at > 5_000_000_000L || other.shape != look.shape) {
            lastLooks[if (look.wide) 1 else 0] = look
            return
        }
        // Keep only the earlier lens's look; this one is replaced each time until the change is long past.
        lastLooks[if (look.wide) 1 else 0] = look
        val a = other.turned
        val b = look.turned
        if (a == null || b == null || Quat.angle(a, b) > 0.3f) return
        val fresh = if (look.wide) LensFix.match(other.rgb, look.rgb) else LensFix.match(look.rgb, other.rgb)
        if (fresh == null) return
        val old = prefs.lensGain
        prefs.lensGain = if (old == null) fresh else FloatArray(3) { old[it] * 0.3f + fresh[it] * 0.7f }
        Log.i(TAG, "lens colours: ${prefs.lensGain?.joinToString()}")
        processor.setLens(lensFix())
    }

    private fun bound() {
        processor.setLens(lensFix())
        turnOutputs()
        applyFlash()
        applyFx()
        camera?.let(::readZoomRange)
        buildZoomRow()
        buildOptions()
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
        slow?.setTorch(flash == 2)
        val cam = camera ?: return
        if (cam.cameraInfo.hasFlashUnit()) cam.cameraControl.enableTorch(videoMode && flash == 2)
    }

    // ---------------------------------------------------------------- capture

    private fun onShutter() {
        if (countdown > 0) {
            // A press during the timer shoots now instead of waiting.
            cancelCountdown()
            fire()
            return
        }
        if (rolling) {
            if (slowRolling) endSlow() else {
                shutter.isEnabled = false
                if (lapsing) processor.stopLapse() else recording?.stop()
            }
            return
        }
        if (world != null) {
            // A press meant to start it, a moment after it started by itself, would end it with nothing to show.
            if ((!worldFlat && android.os.SystemClock.elapsedRealtime() - worldSince < 8000) || world?.enough == false) {
                val now = android.os.SystemClock.elapsedRealtime()
                // A second press soon after means stop: there must always be a way out.
                if (now - worldPressed < 3000) {
                    worldPressed = 0L
                    endWorld(keep = false)
                    hint("World stopped", 2000)
                    return
                }
                worldPressed = now
                hint("Still recording · keep turning. Press again to stop.", 2800)
                voice.tell("Keep turning")
                return
            }
            endWorld(keep = true)
            return
        }
        if (saving || (camera == null && !slowReady)) return
        if (prefs.lutId != null && lut == null) {
            toast("That look is still loading")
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

    private fun fire() = if (mode.turns) startWorld() else if (mode == Mode.SLOW) recordSlow() else if (videoMode) startRecording() else takePhoto()

    /** Tells the picture pipeline whether and how to calm the movement of the phone. */
    private fun applySteady() {
        val cam = camera
        val on = cam != null && videoMode && mode != Mode.SLOW && prefs.steady > 0 && !front && attitude.available
        if (!on || cam == null) {
            processor.setSteady(null, 1f, 0, 1f)
            attitude.stop()
            return
        }
        attitude.start()
        val c = Camera2CameraInfo.from(cam.cameraInfo)
        val focal = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val size = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sensor = if (focal == null || size == null) 0.7f else maxOf(size.width, size.height) / 2 / focal
        // Tall shapes use the sensor's full length, squarer ones its full width.
        val long = if (boundShape <= 0.75f) sensor else sensor * 0.75f / boundShape
        processor.setSteady(attitude, if (prefs.steady == 2 || (mode == Mode.LAPSE && prefs.lapseSpeed >= 5)) 0.74f else 0.87f, held, long / zoomNow.coerceAtLeast(0.1f))
    }

    private fun lockLight(on: Boolean) {
        val cam = camera ?: return
        val b = CaptureRequestOptions.Builder()
        if (on) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
    }

    private fun startWorld() {
        if (mode == Mode.WORLD && prefs.selfieFirst && figure == null && !guide.auto) return selfieNow()
        val cam = camera ?: return
        guide.auto = false
        worldSince = android.os.SystemClock.elapsedRealtime()
        if (developing > 0) {
            toast("Still working on the last photo")
            return
        }
        val c = Camera2CameraInfo.from(cam.cameraInfo)
        val focal = c.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val size = c.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val ratio = cam.cameraInfo.zoomState.value?.zoomRatio ?: 1f
        // The preview is the full 4:3 sensor; its long side is upright.
        val tanY = if (focal == null || size == null) 0.7f else maxOf(size.width, size.height) / 2 / focal / ratio
        val shot = WorldShot(
            this, tanY * 0.75f, tanY, io, BuildConfig.DEBUG && intent.getBooleanExtra("turn", false),
            flat = mode == Mode.PANO,
            onTurn = { _, _ -> },
            onFull = { endWorld(keep = true) },
        )
        if (!shot.available) {
            toast("This phone has no gyroscope, which this mode needs")
            return
        }
        shot.onProgress = { guide.turning(it, worldFlat) }
        world = shot
        worldFlat = mode == Mode.PANO
        showPanel(Panel.NONE)
        say(null)
        lockLight(true)
        shot.start()
        processor.setTap(shot)
        syncUi()
    }

    private fun endWorld(keep: Boolean) {
        val shot = world ?: return
        world = null
        processor.setTap(null)
        lockLight(false)
        val recipe = Recipe(
            lut = lut, lutStrength = prefs.lutStrength / 100f, enhance = prefs.aiEnhance, film = film(),
            phoneStyle = if (prefs.phoneStyle) prefs.clarity / 100f else null, stamp = Stamp.of(prefs),
        )
        if (keep) {
            developing++
            say(if (worldFlat) "Joining the panorama…" else "Building your world…")
            voice.tell(if (worldFlat) "Joining the panorama." else "Building your world.")
        } else {
            say(null)
        }
        val flat = worldFlat
        val me = figure
        figure = null
        shot.stop { sphere ->
            var mine: Uri? = null
            var problem: String? = if (sphere == null) (if (flat) "Turn a little further for a panorama" else "Turn further around to make a world") else null
            if (keep && sphere != null) try {
                if (flat) PhotoSaver.savePanorama(applicationContext, sphere, recipe)
                else mine = PhotoSaver.saveWorld(applicationContext, sphere, shot.front, recipe, me)
            } catch (e: Throwable) {
                Log.e(TAG, "world", e)
                problem = "This was not saved: ${e.message}"
            }
            runOnUiThread {
                if (!keep || isDestroyed) return@runOnUiThread
                developing--
                say(null)
                toast(problem ?: if (flat) "Panorama saved" else "Saved as planet, tunnel and panorama")
                val made = mine
                if (made != null && world == null && !rolling && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                    voice.tell("Done! This is you in your world.")
                    message.postDelayed({
                        if (!isDestroyed) startActivity(Intent(this, ViewerActivity::class.java).putExtra("uri", made.toString()))
                    }, if (prefs.voice > 0) 1800 else 0)
                } else if (mode.turns) voice.tell(problem ?: if (flat) "Panorama saved" else "Your world is ready. Open it and tap Add me.")
                refreshThumb()
            }
        }
        syncUi()
    }

    /** The film texture for the next photo: Auto turns it on, light, for the looks named Film. */
    private fun film(): Film.Level? = when (prefs.filmTexture) {
        0 -> if (lut != null && lutItems.firstOrNull { it.id == prefs.lutId }?.name?.startsWith("Film") == true) Film.LIGHT else null
        2 -> Film.LIGHT
        3 -> Film.STRONG
        else -> null
    }

    private fun recipe() = Recipe(
        lut = lut,
        lutStrength = prefs.lutStrength / 100f,
        enhance = prefs.aiEnhance,
        blur = if (fx == Fx.NONE && (if (mode == Mode.PRODUCT) prefs.backdrop == 0 else mode == Mode.PORTRAIT && prefs.blurMode != 2)) prefs.portraitBlur / 100f else null,
        blurByAi = prefs.blurMode == 0 || mode == Mode.PRODUCT,
        art = if (artFits()) art else Art.NONE,
        film = film(),
        pointed = picked,
        white = mode == Mode.PRODUCT && prefs.trueWhite,
        backdrop = if (mode == Mode.PRODUCT) Studio.BACKDROPS[prefs.backdrop].colour else null,
        // The spot follows what the viewfinder shows, which is mirrored for the front camera.
        focusX = spot().first.let { if (front && !prefs.mirrorSelfie) 1 - it else it },
        focusY = spot().second,
        focusSize = prefs.focusSize / 100f,
        phoneStyle = if (prefs.phoneStyle) prefs.clarity / 100f else null,
        keepNormal = prefs.keepNormal && (prefs.phoneStyle || prefs.aiEnhance || fx != Fx.NONE || mode == Mode.PRODUCT || (mode == Mode.PORTRAIT && prefs.blurMode != 2)),
        night = mode == Mode.NIGHT,
        fx = fx,
        curve = prefs.curve / 100f,
        zoomOut = prefs.zoomOut / 100f,
        spin = processor.spinNow,
        stretch = stretch,
        lens = lensFix(),
        align = prefs.aiEnhance && prefs.straighten,
        // Unmirrored selfies lean the other way than the screen showed.
        roll = tilt.lean?.let { if (front && !prefs.mirrorSelfie) -it else it },
        stamp = Stamp.of(prefs),
    )

    /** Live photos work wherever a single picture is taken from the viewfinder. */
    private fun liveFits() = !videoMode && !mode.turns && mode != Mode.NIGHT

    private fun applyLive() = processor.setLive(if (prefs.live && liveFits()) cacheDir else null)

    private fun toggleLive() {
        prefs.live = !prefs.live
        if (prefs.live) prefs.hdr = false // its changing light would flicker in the clip
        applyLive()
        hint(if (prefs.live) "Live on: open the photo in LumaCam to see it move" else "Live off")
        syncUi()
    }

    private fun toggleHdr() {
        prefs.hdr = !prefs.hdr
        if (prefs.hdr && prefs.live) {
            prefs.live = false
            applyLive()
            hint("HDR on, Live off")
        }
        syncUi()
    }

    private fun toggleSmart() {
        if (prefs.aiEnhance) {
            prefs.aiEnhance = false
            prefs.phoneStyle = prefs.styleBefore
        } else {
            prefs.styleBefore = prefs.phoneStyle
            prefs.phoneStyle = false
            prefs.aiEnhance = true
        }
        hint(if (prefs.aiEnhance) (if (prefs.straighten) "Smart AI on: colour, light, straight lines" else "Smart AI on: colour and light") else "Smart AI off")
        if (panel == Panel.STYLE) showPanel(Panel.STYLE)
        syncUi()
    }

    private fun showGuide() {
        val before = mode.turns && world == null && developing == 0 && panel == Panel.NONE
        val on = before || (mode.turns && world != null)
        if (!on && guide.visibility == View.VISIBLE && !mode.turns) voice.hush()
        guide.visibility = if (on) View.VISIBLE else View.GONE
        voiceBtn.visibility = guide.visibility
        firstBtn.visibility = if (before && mode == Mode.WORLD) View.VISIBLE else View.GONE
        val first = if (figure != null) "You are in ✓" else "Selfie first: " + if (prefs.selfieFirst) "On" else "Off"
        if (firstBtn.text.toString() != first) firstBtn.text = first
        if (on) {
            val text = if (prefs.voice > 0 && voice.silent) "Volume is off" else "Voice: ${Voice.NAMES[prefs.voice]}"
            if (voiceBtn.text.toString() != text) voiceBtn.text = text
        }
        guide.raised = if (mode == Mode.PANO && world == null) dp(70) else dp(8)
        if (before) {
            guide.prepare(mode == Mode.PANO, tilt)
            // After the selfie nobody has to press again.
            if (guide.auto && mode == Mode.WORLD && guide.goodSince > 0 && camera != null &&
                android.os.SystemClock.elapsedRealtime() - guide.goodSince > 2600 && framesSeen > 75 && countdown == 0
            ) startWorld()
        }
    }

    private fun showLevel() {
        showGuide()
        overlay.up = if (prefs.level && !rolling && fx == Fx.NONE && !mode.turns && world == null) tilt.up else null
    }

    /** A message that leaves by itself. */
    private fun hint(text: String, ms: Long = 2000) {
        if (developing > 0 || rolling || saving) return
        say(text)
        message.postDelayed({ if (message.text.toString() == text) say(null) }, ms)
    }

    private fun takePhoto() {
        saving = true
        shutter.isEnabled = false
        val recipe = recipe()
        // The flash comes first: with HDR on as well, the flash was silently left out.
        val flashWanted = mode == Mode.PHOTO && (prefs.flash == 2 || (prefs.flash == 1 && lastIso >= 800))
        val plan = if (flashWanted) null else hdrPlan()
        val wideHidden = lensId != null && lensId in HiddenLens.ids
        val live = if (prefs.live && liveFits() && plan == null) processor.cutLive() else null
        if (wideHidden && flashWanted && camera?.cameraInfo?.hasFlashUnit() != true) {
            // The 0.5x lens has no flash of its own: the main camera's light is borrowed while it shoots.
            borrowedFlash(recipe)
        } else if (flashWanted && !front && camera?.cameraInfo?.hasFlashUnit() == true) {
            // Some phones skip the flash in a photo taken this way; a steady light, on just for the shot, always works.
            lampFlash(recipe, live)
        } else if (wideHidden && mode == Mode.PHOTO && !flashWanted && plan == null && live == null && lastIso >= 250) {
            // The small 0.5x sensor smears detail in dim light; several shots added together keep it.
            say("Low light · hold still")
            recipe.stack = true
            burst(WIDE_SHOTS, ArrayList(), recipe)
        } else if (mode == Mode.NIGHT) {
            say("Night · hold still")
            imageCapture?.flashMode = ImageCapture.FLASH_MODE_OFF
            burst(NIGHT_SHOTS, ArrayList(), recipe)
        } else if (plan == null) {
            capture { file, error ->
                flashFrame()
                photoDone()
                if (file != null) develop(listOf(Shot(file)), recipe, live) else toast("Photo failed: $error")
            }
        } else {
            say("HDR · hold still")
            imageCapture?.flashMode = ImageCapture.FLASH_MODE_OFF
            bracket(plan, 0, ArrayList(), recipe)
        }
    }

    private fun lampFlash(recipe: Recipe, live: java.util.concurrent.Future<LiveCut?>?) {
        val cam = camera ?: return
        imageCapture?.flashMode = ImageCapture.FLASH_MODE_OFF
        say("Flash")
        cam.cameraControl.enableTorch(true)
        // The exposure settles on the light first, then the shot.
        message.postDelayed({
            capture { file, error ->
                try { camera?.cameraControl?.enableTorch(false) } catch (_: Exception) {}
                applyFlash()
                say(null)
                flashFrame()
                photoDone()
                if (file != null) develop(listOf(Shot(file)), recipe, live) else toast("Photo failed: $error")
            }
        }, 800)
    }

    /** The id of a back camera with a flash, for lighting a lens that has none. */
    private fun flashOwner(): String? = try {
        val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        cm.cameraIdList.firstOrNull {
            val c = cm.getCameraCharacteristics(it)
            c.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK
        }
    } catch (e: Exception) {
        null
    }

    private fun borrowedFlash(recipe: Recipe) {
        val cm = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val owner = flashOwner()
        val lit = owner != null && try {
            cm.setTorchMode(owner, true)
            true
        } catch (e: Exception) {
            Log.w(TAG, "borrowed flash", e)
            false
        }
        if (!lit) {
            hint("This phone cannot light the 0.5× lens · use 1× for flash", 3000)
            capture { file, error ->
                flashFrame()
                photoDone()
                if (file != null) develop(listOf(Shot(file)), recipe) else toast("Photo failed: $error")
            }
            return
        }
        say("Flash")
        // A moment for the exposure to settle on the light, then the shot.
        message.postDelayed({
            capture { file, error ->
                try { cm.setTorchMode(owner!!, false) } catch (_: Exception) {}
                say(null)
                flashFrame()
                photoDone()
                if (file != null) develop(listOf(Shot(file)), recipe) else toast("Photo failed: $error")
            }
        }, 900)
    }

    /** Several equal shots for night mode. */
    private fun burst(wanted: Int, shots: ArrayList<Shot>, recipe: Recipe) {
        capture { file, error ->
            if (file != null) {
                // Tiny steps in ev only mark the first shot as the one the others are added to.
                shots += Shot(file, if (shots.isEmpty()) 0f else 0.001f)
                say((if (mode == Mode.NIGHT) "Night · " else "") + "Hold still ${shots.size}/$wanted")
            } else {
                Log.w(TAG, "night shot: $error")
            }
            if (file != null && shots.size < wanted) {
                burst(wanted, shots, recipe)
            } else {
                flashFrame()
                applyFlash()
                photoDone()
                if (shots.isNotEmpty()) develop(shots, recipe) else {
                    say(null)
                    toast("Photo failed: $error")
                }
            }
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
    private fun develop(shots: List<Shot>, recipe: Recipe, live: java.util.concurrent.Future<LiveCut?>? = null) {
        if (io.isShutdown) return
        val slow = shots.size > 1 || !recipe.plain
        developing++
        if (slow) say(if (live != null) "◉ LIVE" else "Processing…")
        io.execute {
            val remark = try {
                PhotoSaver.save(applicationContext, shots, recipe, live)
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
                if (developing == 0 && !rolling) say(null)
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

    /** Without sound, which cannot be sped up along with the picture. */
    private fun startLapse() {
        if (camera == null) return
        val speed = prefs.lapseSpeed
        val file = java.io.File(cacheDir, "lapse_${PhotoSaver.stamp()}.mp4")
        val name = "VID_${PhotoSaver.stamp()}_${speed}x"
        lapsing = true
        lapseSince = android.os.SystemClock.elapsedRealtime()
        processor.startLapse(speed, file) { good ->
            val problem = if (!good) "Time-lapse failed" else try {
                PhotoSaver.publishVideo(applicationContext, file, name)
                null
            } catch (e: Exception) {
                Log.e(TAG, "time-lapse", e)
                "Time-lapse could not be saved: ${e.message}"
            }
            file.delete()
            runOnUiThread {
                lapsing = false
                if (isDestroyed) return@runOnUiThread
                message.removeCallbacks(lapseClock)
                shutter.isEnabled = true
                say(null)
                val made = (android.os.SystemClock.elapsedRealtime() - lapseSince) / 1000f / speed
                if (problem != null) toast(problem)
                else if (made < 2) toast(String.format(Locale.US, "Only %.1f s of video. Record longer, or choose a lower speed.", made))
                syncUi()
                refreshThumb()
            }
        }
        lapseClock.run()
        syncUi()
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (mode == Mode.LAPSE) return startLapse()
        val vc = videoCapture
        if (vc == null) return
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
                    toast("Cannot use this look: ${e.message}")
                    if (panel == Panel.LUT) showPanel(Panel.LUT)
                }
            }
        }
    }

    private fun importLut(uri: Uri) = io.execute {
        try {
            val id = luts.import(uri)
            runOnUiThread {
                toast("Look added to ${luts.folderLabel()}")
                refreshLuts()
                selectLut(id)
            }
        } catch (e: Exception) {
            runOnUiThread { toast("Look was not added: ${e.message}") }
        }
    }

    private fun confirmDeleteLut(item: LutStore.Item) {
        if (item.bundled) {
            toast("Built-in looks cannot be deleted")
            return
        }
        AlertDialog.Builder(this).setTitle("Delete this look?").setMessage(item.name)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                io.execute {
                    val ok = try {
                        luts.delete(item.id)
                    } catch (e: Exception) {
                        false
                    }
                    runOnUiThread {
                        if (!ok) toast("Could not delete this look")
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
                    // A second tap on the chosen look takes it off again, back to the plain picture.
                    if (id != null && prefs.lutId == id) {
                        selectLut(null)
                        hint("Look off", 1200)
                    } else selectLut(id)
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
            cell.addView(picture, LinearLayout.LayoutParams(dp(44), dp(44)))
            cell.addView(label(text, 10f, if (cell.isSelected) AMBER else PAPER).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(60), WRAP).apply { topMargin = dp(2) })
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
        // One slim row under the looks: hold for before, strength, and the rest folded away, so the panel covers
        // as little of the picture as it can.
        val line = row()
        val before = pill("Before") {}
        before.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { processor.setStrength(0f); v.isPressed = true; (v as TextView).highlight(true) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { processor.setStrength(prefs.lutStrength / 100f); v.isPressed = false; (v as TextView).highlight(false) }
            }
            true
        }
        line.addView(before, lp(WRAP, dp(36), margin = dp(2)))
        if (prefs.lutId != null) {
            line.addView(sliderRow("", 200, prefs.lutStrength, { "$it%" }) {
                prefs.lutStrength = it
                processor.setStrength(it / 100f)
            }.apply { getChildAt(0).visibility = View.GONE; minimumHeight = dp(36); getChildAt(2).layoutParams.width = dp(46) }, lp(0, WRAP, 1f))
        } else line.addView(View(this), lp(0, 1, 1f))
        line.addView(pill(if (lutMore) "▾" else "⋯") {
            lutMore = !lutMore
            showPanel(Panel.LUT)
        }, lp(WRAP, dp(36), margin = dp(2)))
        box.addView(line, lp(MATCH, WRAP))
        if (lutMore) {
            val texture = row()
            texture.addView(label("Film texture", 12f), lp(WRAP, WRAP, 0f, dp(6)))
            Film.NAMES.forEachIndexed { i, name ->
                texture.addView(pill(name) {
                    prefs.filmTexture = i
                    hint(if (i == 0) "Film texture comes on by itself for the Film looks" else "Film texture: $name · shows in the saved photo", 2500)
                    showPanel(Panel.LUT)
                }.apply { highlight(prefs.filmTexture == i); setPadding(dp(4), 0, dp(4), 0); minWidth = 0; maxLines = 1 }, lp(0, dp(38), 1f, dp(2)))
            }
            box.addView(texture, lp(MATCH, WRAP))
            box.addView(pill("+ Add look") { pickLut.launch(arrayOf("*/*")) },
                lp(WRAP, dp(40)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(4) })
        }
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

    private fun applyFx() {
        processor.setFx(fx, prefs.zoomOut / 100f, prefs.spin && (fx == Fx.PLANET || fx == Fx.TUNNEL), prefs.curve / 100f)
        applyDof()
    }

    private fun chooseFx(value: Fx) {
        fx = value
        applyFx()
        camera?.let(::readZoomRange)
        buildZoomRow()
        // They all want as much of the scene as the phone can see.
        if (value != Fx.NONE) setZoom(plan.min)
        showPanel(Panel.FX)
    }

    private fun buildArtPanel(): View {
        val box = column()
        box.addView(label("Drawn over every photo after it is taken. Open the gallery to try them on old photos.", 12f, MUTED).apply {
            setPadding(dp(10), dp(4), dp(10), dp(6))
        })
        for ((title, list) in listOf("Drawings" to Art.values().filter { !it.ai }, "AI effects" to Art.values().filter { it.ai })) {
            box.addView(label(title, 12f, AMBER).apply { setPadding(dp(10), dp(4), 0, dp(2)) })
            val line = row()
            for (a in list) line.addView(pill(a.title) {
                art = a
                if (a != Art.NONE) hint(if (artFits()) "${a.title}: added after each photo" else "${a.title} works in photo modes", 2500)
                showPanel(Panel.ART)
            }.apply { highlight(art == a) }, lp(WRAP, dp(44), margin = dp(3)))
            box.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(line) }, lp(MATCH, WRAP))
        }
        return box
    }

    private fun buildFxPanel(): View {
        val box = column()
        val line = row()
        fun add(res: Int, name: String, hint: String, value: Fx) {
            line.addView(Tile(this, res, name) { chooseFx(value) }.apply { show(fx == value, hint) }, lp(0, WRAP, 1f, dp(3)))
        }
        add(R.drawable.ic_grid, "Normal", "no effect", Fx.NONE)
        add(R.drawable.ic_action, "Action", "wide, full", Fx.ACTION)
        add(R.drawable.ic_fisheye, "Fisheye", "round view", Fx.FISHEYE)
        add(R.drawable.ic_planet, "Planet", "small world", Fx.PLANET)
        add(R.drawable.ic_tunnel, "Tunnel", "sky inside", Fx.TUNNEL)
        box.addView(line)
        fun switch(text: String, on: Boolean, action: () -> Unit) = pill(text) {
            action()
            showPanel(Panel.FX)
        }.apply { highlight(on) }
        if (fx == Fx.FISHEYE || fx == Fx.PLANET || fx == Fx.TUNNEL) {
            val sizes = row().apply { gravity = Gravity.CENTER }
            fun size(name: String, value: Int) = sizes.addView(
                switch(name, prefs.zoomOut == value) { prefs.zoomOut = value; applyFx() }, lp(WRAP, dp(44), margin = dp(3)),
            )
            if (fx == Fx.FISHEYE) {
                size("Full frame", 0)
                size("Dark corners", 50)
                size("Small circle", 100)
            } else {
                size("Large", 0)
                size("Medium", 50)
                size("Small", 100)
            }
            box.addView(sizes)
            box.addView(sliderRow("Zoom out", 100, prefs.zoomOut, { if (it == 100) "Full" else "$it%" }) {
                prefs.zoomOut = it
                applyFx()
            })
        }
        if (fx == Fx.FISHEYE) {
            box.addView(sliderRow("Bulge", 100, prefs.curve, { if (it == 100) "Max" else "$it%" }) {
                prefs.curve = it
                applyFx()
            })
        }
        if (fx == Fx.PLANET || fx == Fx.TUNNEL) {
            box.addView(label("Works live and in video from one view. For a full 360° world, use the WORLD mode.", 12f, MUTED)
                .apply { setPadding(dp(6), dp(2), dp(6), dp(2)) })
        }
        if (fx != Fx.NONE && !videoMode) {
            val line2 = row().apply { gravity = Gravity.CENTER }
            val finish = if (prefs.phoneStyle) "Luma Natural" else if (prefs.aiEnhance) "AI Enhance" else "Normal"
            line2.addView(pill("Finish: $finish") { showPanel(Panel.STYLE) }, lp(WRAP, dp(44), margin = dp(3)))
            line2.addView(switch(if (prefs.keepNormal) "Normal copy: on" else "Normal copy: off", prefs.keepNormal) {
                prefs.keepNormal = !prefs.keepNormal
            }, lp(WRAP, dp(44), margin = dp(3)))
            box.addView(line2)
        }
        if (fx != Fx.NONE && videoMode && !prefs.stabilize) {
            box.addView(label("Turn on Steady in the menu for smoother rides.", 12f, MUTED).apply { setPadding(dp(6), dp(2), dp(6), dp(2)) })
        }
        if (fx == Fx.PLANET || fx == Fx.TUNNEL) {
            box.addView(pill(if (prefs.spin) "Spin: on" else "Spin: off") {
                prefs.spin = !prefs.spin
                applyFx()
                showPanel(Panel.FX)
            }.apply { highlight(prefs.spin) }, lp(WRAP, dp(44)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        return box
    }

    private fun buildBlurPanel(): View = column().apply {
        if (mode == Mode.PRODUCT) {
            addView(sliderRow("Depth", 100, prefs.portraitBlur, ::apertureText) {
                prefs.portraitBlur = it
                applyDof()
            })
            return@apply
        }
        val line = row()
        fun add(res: Int, name: String, hint: String, value: Int) {
            line.addView(Tile(this@MainActivity, res, name) {
                prefs.blurMode = value
                applyDof()
                showPanel(Panel.BLUR)
            }.apply { show(prefs.blurMode == value, hint) }, lp(0, WRAP, 1f, dp(3)))
        }
        add(R.drawable.ic_enhance, "AI subject", "cuts out", 0)
        add(R.drawable.ic_spot, "Focus spot", "no AI", 1)
        add(R.drawable.ic_grid, "Normal", "no blur", 2)
        addView(line)
        if (prefs.blurMode != 2) addView(sliderRow("Depth", 100, prefs.portraitBlur, ::apertureText) {
            prefs.portraitBlur = it
            applyDof()
        })
        if (prefs.blurMode == 1) addView(sliderRow("Spot size", 100, prefs.focusSize, { "$it%" }) {
            prefs.focusSize = it
            applyDof()
        })
        val hint = when (prefs.blurMode) {
            0 -> if (videoMode) "Follows people. Without a person it uses the spot you tap."
            else "Works on people and things. The saved photo has finer edges than this preview."
            1 -> "Tap the picture to move the sharp spot."
            else -> "A plain picture, as the lens sees it."
        }
        addView(label(hint, 12f, MUTED).apply { setPadding(dp(6), dp(2), dp(6), dp(2)) })
    }

    /** The finish of photos: the camera's own, iPhone style, or chosen by the AI. */
    private fun buildStylePanel(): View = column().apply {
        val line = row()
        fun add(res: Int, name: String, hint: String, phone: Boolean, ai: Boolean) {
            line.addView(Tile(this@MainActivity, res, name) {
                prefs.phoneStyle = phone
                prefs.aiEnhance = ai
                showPanel(Panel.STYLE)
            }.apply { show(prefs.phoneStyle == phone && prefs.aiEnhance == ai, hint) }, lp(0, WRAP, 1f, dp(3)))
        }
        add(R.drawable.ic_grid, "Normal", "as shot", false, false)
        add(R.drawable.ic_style, "Luma Natural", "bright, soft", true, false)
        add(R.drawable.ic_enhance, "AI Enhance", "by scene", false, true)
        addView(line)
        if (prefs.phoneStyle) addView(sliderRow("Clarity", 100, prefs.clarity, { "$it%" }) { prefs.clarity = it })
        if (prefs.aiEnhance) addView(pill(if (prefs.straighten) "Straighten lines: on" else "Straighten lines: off") {
            prefs.straighten = !prefs.straighten
            showPanel(Panel.STYLE)
        }.apply { highlight(prefs.straighten) }, lp(WRAP, dp(44)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) })
        if (prefs.phoneStyle || prefs.aiEnhance) {
            addView(pill(if (prefs.keepNormal) "Also keep normal photo: on" else "Also keep normal photo: off") {
                prefs.keepNormal = !prefs.keepNormal
                showPanel(Panel.STYLE)
            }.apply { highlight(prefs.keepNormal) }, lp(WRAP, dp(44)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        addView(label(
            if ((prefs.phoneStyle || prefs.aiEnhance) && prefs.keepNormal) "Open the photo and hold the compare button to see the normal one."
            else "The finish appears in the saved photo.", 12f, MUTED,
        ).apply { setPadding(dp(6), dp(2), dp(6), dp(2)) })
    }

    /** The speeds of time-lapse and slow motion. */
    private fun buildOptions() {
        optionRow.removeAllViews()
        val values = when (mode) {
            Mode.LAPSE -> LAPSE_SPEEDS
            Mode.SLOW -> slowRates
            else -> emptyList()
        }
        if (mode == Mode.MACRO) {
            buildMacroOptions()
            return
        }
        if (mode == Mode.VIDEO) {
            buildSteadyOptions()
            return
        }
        if (mode == Mode.PRODUCT) {
            buildProductOptions()
            return
        }
        if (mode.blurs) {
            buildBlurOptions()
            return
        }
        optionRow.visibility = if (values.isEmpty() || rolling) View.GONE else View.VISIBLE
        val now = if (mode == Mode.LAPSE) prefs.lapseSpeed else slowRates.minByOrNull { abs(it - prefs.slowFps) }
        for (v in values) {
            val name = if (mode == Mode.LAPSE) "$v×" else "$v fps"
            optionRow.addView(pill(name) {
                if (rolling) return@pill
                if (mode == Mode.LAPSE) {
                    prefs.lapseSpeed = v
                    buildOptions()
                    applySteady()
                    lapseHint()
                } else if (v != now) {
                    prefs.slowFps = v
                    bind()
                }
            }.apply {
                highlight(v == now)
                background = if (v == now) glass(22, 0x40FFFFFF) else null
                setPadding(dp(4), 0, dp(4), 0)
            }, lp(if (mode == Mode.LAPSE) dp(48) else dp(72), dp(44)))
        }
    }

    /** Every back lens the phone lets us use. Which one gets closest differs from phone to phone, so all can be tried. */
    private fun macroLenses(): List<String> {
        val p = provider ?: return emptyList()
        val main = try {
            Camera2CameraInfo.from(p.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)).cameraId
        } catch (e: IllegalArgumentException) {
            return emptyList()
        }
        return p.availableCameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
            .map { Camera2CameraInfo.from(it).cameraId }.filter { it != main && it !in macroBad }
    }

    private fun macroChoice(): String? = prefs.macroLens.takeIf { it in macroLenses() }

    private fun buildMacroOptions() {
        val now = macroChoice()
        val wide = backLenses.firstOrNull { it.ratio < 0.85f }?.id
        fun add(text: String, id: String?) = optionRow.addView(pill(text) {
            if (saving) return@pill
            prefs.macroLens = id ?: ""
            zoom = if (id == null) 2f else 1f
            applyZoom()
            buildOptions()
            macroHint()
        }.apply {
            highlight(id == now)
            background = if (id == now) glass(22, 0x40FFFFFF) else null
            setPadding(dp(4), 0, dp(4), 0)
        }, lp(dp(68), dp(44)))
        add("Main", null)
        for (id in macroLenses()) add(if (id == wide) "Wide" else "Lens $id", id)
        optionRow.visibility = View.VISIBLE
    }

    private fun buildSteadyOptions() {
        fun add(text: String, value: Int, width: Int) = optionRow.addView(pill(text) {
            if (rolling || prefs.steady == value) return@pill
            prefs.steady = value
            bind()
        }.apply {
            highlight(prefs.steady == value)
            background = if (prefs.steady == value) glass(22, 0x40FFFFFF) else null
            setPadding(dp(4), 0, dp(4), 0)
        }, lp(dp(width), dp(44)))
        add("Normal", 0, 72)
        add("Steady", 1, 72)
        add("Super steady", 2, 104)
        optionRow.visibility = if (rolling) View.GONE else View.VISIBLE
    }

    private fun macroHint() {
        val d = camera?.let {
            Camera2CameraInfo.from(it.cameraInfo).getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        } ?: 0f
        say(if (d > 0.5f) "Go in close, down to about ${(100 / d).roundToInt()} cm, and tap to focus"
        else "This lens has a fixed focus: move closer or further until it is sharp")
        message.postDelayed({ if (mode == Mode.MACRO && developing == 0 && !saving) say(null) }, 5000)
    }

    /** What stands behind the product, and whether white becomes white. */
    private fun buildProductOptions() {
        fun add(text: String, on: Boolean, width: Int, action: () -> Unit) = optionRow.addView(pill(text, action).apply {
            highlight(on)
            background = if (on) glass(22, 0x40FFFFFF) else null
            setPadding(dp(4), 0, dp(4), 0)
        }, lp(dp(width), dp(44)))
        fun choose(i: Int) {
            prefs.backdrop = i
            applyDof()
            buildOptions()
        }
        add(if (prefs.backdrop == 0) "Blur ${apertureText(prefs.portraitBlur)}" else "Blur", prefs.backdrop == 0, 78) {
            if (prefs.backdrop == 0) togglePanel(Panel.BLUR) else choose(0)
        }
        Studio.BACKDROPS.forEachIndexed { i, b ->
            if (b.colour == null) return@forEachIndexed
            val v = View(this).apply {
                contentDescription = "Backdrop ${b.title}"
                isSelected = prefs.backdrop == i
                foreground = android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(b.colour)
                    setStroke(dp(if (isSelected) 3 else 1), if (isSelected) AMBER else 0x66FFFFFF)
                }, dp(7))
                setOnClickListener { choose(i) }
            }
            optionRow.addView(v, lp(dp(42), dp(44)))
        }
        add("True white", prefs.trueWhite, 84) {
            prefs.trueWhite = !prefs.trueWhite
            applyDof()
            buildOptions()
        }
        optionRow.visibility = View.VISIBLE
    }

    /** The kinds of blur stay in reach all the time; the last button opens the sliders. */
    private fun buildBlurOptions() {
        fun add(text: String, on: Boolean, width: Int, action: () -> Unit) = optionRow.addView(pill(text, action).apply {
            highlight(on)
            background = if (on) glass(22, 0x40FFFFFF) else null
            setPadding(dp(4), 0, dp(4), 0)
        }, lp(dp(width), dp(44)))
        fun kind(text: String, value: Int) = add(text, prefs.blurMode == value, 62) {
            prefs.blurMode = value
            applyDof()
            buildOptions()
            if (panel == Panel.BLUR) showPanel(Panel.BLUR)
        }
        kind("AI", 0)
        kind("Spot", 1)
        kind("Off", 2)
        add("Depth ${apertureText(prefs.portraitBlur)}", panel == Panel.BLUR, 110) { togglePanel(Panel.BLUR) }
        optionRow.visibility = if (rolling) View.GONE else View.VISIBLE
    }

    /** Width over height of the picture as seen on the upright phone. */
    private fun shape(m: Mode = mode): Float = when {
        m.turns -> 3f / 4f
        m == Mode.SLOW -> 9f / 16f
        else -> when (if (m.video) prefs.videoShape else prefs.photoShape) {
            0 -> {
                val w = root.width - root.paddingLeft - root.paddingRight
                val h = root.height - root.paddingTop - root.paddingBottom
                if (w > 0 && h > 0) (w.toFloat() / h).coerceIn(0.4f, 0.75f) else 9f / 19.5f
            }
            1 -> 3f / 4f
            2 -> 9f / 16f
            else -> 1f
        }
    }

    /** Puts the viewfinder between the controls when it fits there, and behind them when it is taller. */
    private fun placeFrame() {
        val w = root.width - root.paddingLeft - root.paddingRight
        val h = root.height - root.paddingTop - root.paddingBottom
        if (w <= 0 || h <= 0 || stage.height == 0) return
        val r = if (boundShape > 0) boundShape else shape()
        var fw = w
        var fh = (w / r).roundToInt()
        if (fh > h) {
            fh = h
            fw = (h * r).roundToInt()
        }
        // 16:9 pictures would end in the middle of the mode buttons; they stop just above them instead.
        val room = bottomRow.top - dp(8) - stage.top
        if (r > 0.53f && fh > stage.height && fh > room && room > 0) {
            fh = room
            fw = (fh * r).roundToInt()
        }
        val top = if (fh <= stage.height) stage.top + (stage.height - fh) / 2 else minOf(stage.top, h - fh)
        // The zoom buttons sit fully below the picture where there is room, otherwise fully inside it, never across its edge.
        val gap = if (fh <= stage.height) stage.top + stage.height - top - fh else 0
        val lift = if (gap < dp(4) || gap >= dp(60)) 0 else gap + dp(2)
        (lower.layoutParams as FrameLayout.LayoutParams).let {
            if (it.bottomMargin != lift) {
                it.bottomMargin = lift
                lower.requestLayout()
            }
        }
        val old = frame.layoutParams as FrameLayout.LayoutParams
        if (old.width == fw && old.height == fh && old.topMargin == top) return
        // Messages sit wholly inside the picture, never across its upper edge.
        (notes.layoutParams as FrameLayout.LayoutParams).topMargin = (top - stage.top).coerceAtLeast(0) + dp(4)
        notes.requestLayout()
        frame.layoutParams = FrameLayout.LayoutParams(fw, fh, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = top }
    }

    /** The picture-shape button at the side: shows the current one, opens into all four. */
    private fun buildShapes() {
        shapeBox.removeAllViews()
        shapeRow.removeAllViews()
        val now = if (videoMode) prefs.videoShape else prefs.photoShape
        fun add(to: LinearLayout, i: Int, action: () -> Unit) = to.addView(pill(SHAPES[i], action).apply {
            contentDescription = "Shape ${SHAPES[i]}"
            highlight(i == now)
            background = if (shapesOpen && to === shapeRow && i == now) glass(22, 0x40FFFFFF) else null
            setPadding(dp(2), 0, dp(2), 0)
        }, lp(dp(if (to === shapeRow) 60 else 52), dp(44)))
        add(shapeBox, now) {
            shapesOpen = !shapesOpen
            buildShapes()
        }
        shapeRow.visibility = if (shapesOpen && shapeBox.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        if (shapesOpen) for (i in SHAPES.indices) add(shapeRow, i) {
            shapesOpen = false
            if (i != now && !rolling && !saving) {
                if (videoMode) prefs.videoShape = i else prefs.photoShape = i
                bind()
            }
            buildShapes()
        }
    }

    /** Where the tapped spot is in the upright picture, whichever way the phone is held. */
    private fun spot(): Pair<Float, Float> = when (held) {
        Surface.ROTATION_90 -> spotY to 1 - spotX
        Surface.ROTATION_270 -> 1 - spotY to spotX
        Surface.ROTATION_180 -> 1 - spotX to 1 - spotY
        else -> spotX to spotY
    }

    private fun applyDof() {
        val studio = mode == Mode.PRODUCT && fx == Fx.NONE
        processor.setFinder(mode.cuts)
        processor.setStudio(studio && prefs.trueWhite, if (studio) Studio.BACKDROPS[prefs.backdrop].colour else null)
        val kind = if (!mode.blurs || fx != Fx.NONE) Dof.OFF else if (studio) Dof.SUBJECT else when (prefs.blurMode) {
            0 -> Dof.SUBJECT
            1 -> Dof.SPOT
            else -> Dof.OFF
        }
        val (x, y) = spot()
        processor.setDof(kind, prefs.portraitBlur / 100f, x, y, prefs.focusSize / 100f)
    }

    private fun buildMenu(): View {
        val box = column()
        tiles.clear()
        val all = listOf<Triple<String, Int, () -> Unit>>(
            Triple("HDR", R.drawable.ic_hdr) { toggleHdr() },
            Triple("Flash", R.drawable.ic_flash) { nextFlash() },
            Triple("Timer", R.drawable.ic_timer) {
                prefs.timer = when (prefs.timer) { 0 -> 3; 3 -> 10; else -> 0 }
                syncUi()
            },
            Triple("Live", R.drawable.ic_live) { toggleLive() },
            Triple("AI & style", R.drawable.ic_enhance) { showPanel(Panel.STYLE) },
            Triple("Looks", R.drawable.ic_lut) { showPanel(Panel.LUT) },
            Triple("Lens FX", R.drawable.ic_planet) { showPanel(Panel.FX) },
            Triple("Art", R.drawable.ic_art) { showPanel(Panel.ART) },
            Triple("Pro", R.drawable.ic_pro) { showPanel(Panel.PRO) },
            Triple("Touch shot", R.drawable.ic_touch) { prefs.touchShoot = !prefs.touchShoot; syncUi() },
            Triple("Watermark", R.drawable.ic_watermark) { startActivity(Intent(this, WatermarkActivity::class.java)) },
            Triple("Grid", R.drawable.ic_grid) { prefs.grid = !prefs.grid; syncUi() },
            Triple("Level", R.drawable.ic_level) { prefs.level = !prefs.level; showLevel(); syncUi() },
            Triple("4K video", R.drawable.ic_quality) { prefs.uhdVideo = !prefs.uhdVideo; rebindVideo() },
            Triple("Steady", R.drawable.ic_steady) { prefs.steady = (prefs.steady + 1) % 3; rebindVideo() },
            Triple("Mirror", R.drawable.ic_flip) { prefs.mirrorSelfie = !prefs.mirrorSelfie; syncUi() },
            Triple("Settings", R.drawable.ic_settings) {
                if (!rolling) startActivity(Intent(this, SettingsActivity::class.java))
            },
        )
        // Five across, so every tile (Settings too) fits without being cut off; it scrolls if a screen is still too short.
        for (part in all.chunked(5)) {
            val line = row()
            for (i in 0 until 5) {
                val item = part.getOrNull(i)
                if (item == null) { line.addView(View(this), lp(0, 1, 1f, dp(2))); continue }
                val (name, res, action) = item
                val tile = Tile(this, res, name, small = true, onClick = action)
                tiles[name] = tile
                line.addView(tile, lp(0, WRAP, 1f, dp(2)))
            }
            box.addView(line)
        }
        return ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(box) }
    }

    private fun nextFlash() {
        prefs.flash = if (videoMode) (if (prefs.flash == 2) 0 else 2) else (prefs.flash + 1) % 3
        applyFlash()
        syncUi()
    }

    private fun rebindVideo() {
        if (videoMode && !rolling) bind() else syncUi()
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
        root = FrameLayout(this).apply {
            setBackgroundColor(INK)
            fitsSystemWindows = true
        }
        // The viewfinder lies underneath, so that tall pictures can reach behind the controls.
        val controls = column()

        // Top: live exposure on the left, quick switches in one glass capsule on the right.
        val top = row().apply { setPadding(dp(14), dp(6), dp(12), dp(6)) }
        info = label("", 11.5f).apply { typeface = android.graphics.Typeface.MONOSPACE }
        top.addView(info, lp(0, WRAP, 1f))
        val capsule = row().apply {
            background = glass(24)
            setPadding(dp(4), 0, dp(4), 0)
        }
        hdrBtn = icon(R.drawable.ic_hdr, "HDR") { toggleHdr() }
        flashBtn = icon(R.drawable.ic_flash, "Flash") { nextFlash() }
        liveBtn = icon(R.drawable.ic_live, "Live photo") { toggleLive() }
        lutBtn = icon(R.drawable.ic_lut, "Luma Looks") { togglePanel(Panel.LUT) }
        fxBtn = icon(R.drawable.ic_planet, "Lens effects") { togglePanel(Panel.FX) }
        menuBtn = icon(R.drawable.ic_menu, "All controls") { togglePanel(Panel.MENU) }
        for (v in listOf(hdrBtn, flashBtn, liveBtn, lutBtn, fxBtn, menuBtn)) capsule.addView(v, lp(dp(44), dp(46)))
        top.addView(capsule, lp(WRAP, WRAP))
        controls.addView(top, lp(MATCH, WRAP))

        stage = FrameLayout(this)
        frame = FrameLayout(this)
        slowView = android.view.TextureView(this).apply { visibility = View.GONE }
        previewView = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        overlay = OverlayView(this)
        message = label("", 14f).apply {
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
        frame.addView(slowView, FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
        guide = TurnGuide(this).apply { visibility = View.GONE }
        frame.addView(guide, FrameLayout.LayoutParams(MATCH, MATCH))
        voice = Voice(this, prefs).apply { onProblem = ::toast }
        guide.voice = voice
        voiceBtn = pill("") {
            if (prefs.voice > 0 && voice.silent) {
                voice.showVolume()
                return@pill
            }
            prefs.voice = (prefs.voice + 1) % 3
            voice.choose()
            if (prefs.voice > 0) voice.showVolume()
            showGuide()
        }.apply { visibility = View.GONE }
        firstBtn = pill("") {
            if (figure != null) figure = null else prefs.selfieFirst = !prefs.selfieFirst
            guide.auto = false
            showGuide()
        }.apply { visibility = View.GONE }
        val pills = column().apply { gravity = Gravity.END }
        pills.addView(voiceBtn, lp(WRAP, dp(44)))
        pills.addView(firstBtn, lp(WRAP, dp(44)).apply { topMargin = dp(8) })
        frame.addView(pills, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(10), dp(10), 0) })
        frame.addView(big, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(frame, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(controls, FrameLayout.LayoutParams(MATCH, MATCH))
        stage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> root.post(::placeFrame) }
        shapeBox = column().apply { background = glass(25, 0x8C101216.toInt()) }
        notes = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        notes.addView(message, lp(WRAP, WRAP, margin = dp(6)))
        notes.addView(updateBtn, lp(WRAP, WRAP, margin = dp(6)))
        stage.addView(notes, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        // Panels float over the viewfinder, so opening one never shrinks the picture.
        lower = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        panelBox = FrameLayout(this).apply {
            background = glass(26, 0xE6101317.toInt())
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isClickable = true
            visibility = View.GONE
        }
        zoomRow = row().apply {
            gravity = Gravity.CENTER
            background = glass(26, 0xB3101216.toInt())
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
        optionRow = row().apply {
            gravity = Gravity.CENTER
            background = glass(26, 0xB3101216.toInt())
            visibility = View.GONE
        }
        shapeRow = row().apply {
            gravity = Gravity.CENTER
            background = glass(26, 0xB3101216.toInt())
            visibility = View.GONE
        }
        lower.addView(shapeRow, lp(WRAP, WRAP).apply { bottomMargin = dp(10) })
        lower.addView(optionRow, lp(WRAP, WRAP).apply { bottomMargin = dp(10) })
        lower.addView(zoomControl, lp(MATCH, WRAP))
        stage.addView(lower, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        controls.addView(stage, lp(MATCH, 0, 1f))

        shutter = ShutterButton(this).apply { setOnClickListener { onShutter() } }
        val press = FrameLayout(this)
        press.addView(shutter, FrameLayout.LayoutParams(dp(82), dp(82), Gravity.CENTER))
        press.addView(shapeBox, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dp(22) })
        smartBtn = pill("✦ AI") { toggleSmart() }.apply {
            contentDescription = "Smart AI"
            setPadding(dp(4), 0, dp(4), 0)
            setOnLongClickListener { togglePanel(Panel.STYLE); true }
        }
        press.addView(smartBtn, FrameLayout.LayoutParams(dp(60), dp(48), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(22) })
        controls.addView(press, lp(MATCH, WRAP).apply {
            topMargin = dp(14)
            bottomMargin = dp(14)
        })

        // Bottom: last photo, modes, switch camera.
        val bottom = row().apply { setPadding(dp(16), 0, dp(16), dp(18)) }
        bottomRow = bottom
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1C2128.toInt()) }
            clipToOutline = true
            contentDescription = "Open gallery"
            setOnClickListener { startActivity(Intent(this@MainActivity, GalleryActivity::class.java)) }
        }
        val modes = row().apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        modeScroll = HorizontalScrollView(this).apply {
            background = glass(26)
            clipToOutline = true
            isHorizontalScrollBarEnabled = false
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            addView(modes)
        }
        modeTabs = Mode.entries.associateWith { m ->
            label(m.title, 12f).apply {
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                setOnClickListener { setMode(m) }
                setPadding(dp(14), 0, dp(14), 0)
                modes.addView(this, lp(WRAP, dp(44)))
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
        bottom.addView(modeScroll, LinearLayout.LayoutParams(0, dp(52), 1f).apply { setMargins(dp(12), 0, dp(12), 0) })
        bottom.addView(flipBtn, lp(dp(52), dp(52)))
        controls.addView(bottom, lp(MATCH, WRAP))
        setContentView(root)
        setupGestures()
        syncUi()
        centreMode()
    }

    /** Refreshes the exposure readout once a second. */
    private val readout = object : Runnable {
        override fun run() {
            info.text = if (camera == null && !slowReady) "" else "ISO $lastIso\n${shutterLabel(lastShutterNs)}"
            info.postDelayed(this, 1000)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                if ((camera == null && !slowReady) || mode.turns) return false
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
                val shoot = prefs.touchShoot && !videoMode && !mode.turns && countdown == 0 && !saving
                if (shoot && (focus != null || fx != Fx.NONE)) {
                    onShutter()
                    return true
                }
                if (focus != null || fx != Fx.NONE) return false
                if (mode.blurs) {
                    spotX = (e.x / overlay.width).coerceIn(0f, 1f)
                    spotY = (e.y / overlay.height).coerceIn(0f, 1f)
                    applyDof()
                    if (mode == Mode.PRODUCT || prefs.blurMode == 0) {
                        picked = true
                        spot().let { (u, v) -> processor.setPick(u, v) }
                        hint("Subject picked")
                    }
                }
                val point = previewView.meteringPointFactory.createPoint(e.x, e.y)
                val focused = cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                if (shoot) {
                    // Shoot as soon as it is sharp, but do not wait for ever on a blank wall.
                    var done = false
                    val go = Runnable {
                        if (!done && !isDestroyed) {
                            done = true
                            onShutter()
                        }
                    }
                    focused.addListener(go, ContextCompat.getMainExecutor(this@MainActivity))
                    overlay.postDelayed(go, 1500)
                }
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
        if (next == mode || rolling || saving || world != null) return
        cancelCountdown()
        // The turn is made with the back camera, and as wide as it goes.
        val backOnly = next.turns || next == Mode.MACRO || next == Mode.SLOW
        val rebind = next.kind != mode.kind || (backOnly && front) || shape(next) != boundShape
        if (backOnly) front = false
        if (next == Mode.MACRO) zoom = if (macroChoice() == null) 2f else 1f
        else if (mode == Mode.MACRO) zoom = 1f
        mode = next
        guide.auto = false
        figure = null
        if (next == Mode.WORLD) message.postDelayed({ selfieNow() }, 400)
        if (developing == 0) say(null)
        picked = false
        processor.setPick(null, null)
        if (mode.cuts && !previews.isShutdown) previews.execute { Ai.warmUp() }
        if ((mode.blurs || mode == Mode.SLOW || mode.turns) && fx != Fx.NONE) {
            fx = Fx.NONE
        }
        applyFx()
        applyLive()
        showLevel()
        shapesOpen = false
        showPanel(Panel.NONE)
        buildOptions()
        if (provider != null && rebind) bind() else {
            camera?.let(::readZoomRange)
            buildZoomRow()
            syncUi()
        }
        if (mode.turns) {
            turnOutputs()
            setZoom(if (mode == Mode.PANO) 1f else plan.min)
        }
        if (mode == Mode.MACRO) macroHint()
        if (!rebind) applySteady()
        if (mode == Mode.LAPSE) lapseHint()
        centreMode()
    }

    private fun centreMode() = modeScroll.post {
        val v = modeTabs.getValue(mode)
        modeScroll.smoothScrollTo(v.left + v.width / 2 - modeScroll.width / 2, 0)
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
            Panel.STYLE -> buildStylePanel()
            Panel.ART -> buildArtPanel()
            Panel.NONE -> null
        }?.let(panelBox::addView)
        panelBox.visibility = if (p == Panel.NONE) View.GONE else View.VISIBLE
        if (p != Panel.NONE) zoomControl.close()
        syncUi()
    }

    /** Works out what the current camera can do; called whenever the camera or the lens effect changes. */
    private fun readZoomRange(cam: Camera) {
        val state = cam.cameraInfo.zoomState.value
        // Fisheye and Action bend the main lens's picture: the soft 0.5x lens is left out of them.
        val wide = if (front || mode == Mode.MACRO || mode.cuts || fx == Fx.FISHEYE || fx == Fx.ACTION) null else backLenses.firstOrNull { it.ratio in 0.3f..0.85f }?.ratio
        // While the ultrawide is in use, the main lens is assumed to reach the dial's end like it does itself.
        val least = if (lensId == null) state?.minZoomRatio ?: 1f else 1f
        // The wide view is too soft for a clean cut-out.
        val mainMin = if (mode.cuts) maxOf(1f, least) else least
        val mainMax = if (lensId == null) state?.maxZoomRatio ?: 1f else ZoomPlan.MAX
        plan = ZoomPlan(wide, mainMin, mainMax, canStretch = mode != Mode.SLOW && mode != Mode.WORLD && !mode.cuts)
        dial.stops = plan.stops
        dial.mainFocal = if (front) 0f else mainFocal
        applyZoom()
    }

    private fun setZoom(value: Float) {
        if (world != null) return // the lens must stay as it is while turning
        zoom = value
        applyZoom()
    }

    /** Brings lens, digital zoom and wide stretch in line with [zoom]. */
    private fun applyZoom() {
        slow?.let {
            zoom = zoom.coerceIn(slowMin, ZoomPlan.MAX)
            if (slowRolling) zoom = if (slowWide) zoom.coerceAtMost(0.99f) else zoom.coerceAtLeast(1f)
            if ((zoom < 0.995f) != slowWide) {
                bind() // the other lens is another camera
                return
            }
            it.setZoom(if (slowWide) zoom / 0.6f else zoom)
            dial.zoom = zoom
            updateZoomChips()
            return
        }
        val cam = camera ?: return
        val step = plan.at(zoom, lockedTo = if (rolling || saving) lensId != null else null)
        zoom = step.zoom
        val lens = if (mode == Mode.MACRO) macroChoice() else if (step.useWide) backLenses.firstOrNull { it.ratio in 0.3f..0.85f }?.id else null
        if (!front && lens != lensId) {
            // The 0.5x lens has fixed focus: anything nearer than about 35 cm comes out soft.
            if (lens != null && lensId == null && mode == Mode.PHOTO && mainFocus > 2.8f && android.os.SystemClock.elapsedRealtime() - mainFocusAt < 3000)
                hint("Too close for 0.5× · it cannot focus this near, use 1×", 3500)
            lensId = lens
            lensRetried = false
            bind() // comes back here through readZoomRange
            return
        }
        // Lens effects already bend in everything the lens sees.
        stretch = if (fx == Fx.NONE) step.stretch else 1f
        processor.setStretch(stretch)
        val state = cam.cameraInfo.zoomState.value
        if (state != null) {
            zoomNow = step.cameraRatio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
            cam.cameraControl.setZoomRatio(zoomNow)
        }
        applySteady()
        dial.zoom = zoom
        updateZoomChips()
    }

    private fun buildZoomRow() {
        zoomRow.removeAllViews()
        if (camera == null && slow == null) return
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
        val busy = rolling || world != null
        zoomControl.visibility = if (panel == Panel.MENU) View.GONE else if (mode == Mode.WORLD || world != null) View.INVISIBLE else View.VISIBLE
        showGuide()
        val photo = mode == Mode.PHOTO
        val flash = prefs.flash
        val flashOn = if (videoMode) flash == 2 else flash != 0
        hdrBtn.highlight(prefs.hdr && photo)
        hdrBtn.isEnabled = photo
        hdrBtn.alpha = if (photo) 1f else 0.35f
        flashBtn.highlight(flashOn)
        val effects = mode != Mode.SLOW
        shapeBox.visibility = if (busy || mode == Mode.SLOW || mode.turns || panel != Panel.NONE) View.GONE else View.VISIBLE
        buildShapes()
        if (mode.blurs) buildOptions()
        fun usable(v: View, on: Boolean) {
            v.isEnabled = on
            v.alpha = if (on) 1f else 0.35f
        }
        val styled = prefs.aiEnhance || prefs.phoneStyle
        liveBtn.highlight(prefs.live && liveFits())
        usable(liveBtn, liveFits())
        smartBtn.highlight(prefs.aiEnhance)
        smartBtn.visibility = if (videoMode || busy) View.GONE else View.VISIBLE
        usable(lutBtn, effects)
        usable(fxBtn, effects && mode != Mode.WORLD)
        optionRow.visibility = if (optionRow.childCount == 0 || busy || panel == Panel.MENU) View.GONE else View.VISIBLE
        lutBtn.highlight(lut != null && effects)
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
        tiles["AI & style"]?.show(
            styled && !videoMode,
            if (videoMode) "Photo only" else if (prefs.phoneStyle) "Luma Natural" else if (prefs.aiEnhance) "AI" else "Normal",
            !videoMode,
        )
        tiles["Looks"]?.show(lut != null, lutItems.firstOrNull { it.id == prefs.lutId }?.name ?: "Original")
        tiles["Lens FX"]?.show(fx != Fx.NONE, fx.title, effects)
        tiles["Art"]?.show(art != Art.NONE && artFits(), if (artFits()) art.title else "Photo only", artFits())
        val manual = iso != null || shutterNs != null || focus != null ||
            whiteBalance != CameraMetadata.CONTROL_AWB_MODE_AUTO
        tiles["Pro"]?.show(manual, if (manual) "Manual" else "Auto")
        tiles["Live"]?.show(prefs.live && liveFits(), if (liveFits()) onOff(prefs.live) else "Photo only", liveFits())
        tiles["Touch shot"]?.show(prefs.touchShoot && !videoMode, if (videoMode) "Photo only" else onOff(prefs.touchShoot), !videoMode)
        tiles["Watermark"]?.show(prefs.watermark > 0, listOf("Off", "Name", "Time", "Both")[prefs.watermark])
        tiles["Level"]?.show(prefs.level, onOff(prefs.level))
        tiles["Grid"]?.show(prefs.grid, onOff(prefs.grid))
        tiles["4K video"]?.show(prefs.uhdVideo, onOff(prefs.uhdVideo), !busy)
        tiles["Steady"]?.show(prefs.stabilize, arrayOf("Off", "On", "Super")[prefs.steady], !busy)
        tiles["Mirror"]?.show(prefs.mirrorSelfie, "Selfie " + onOff(prefs.mirrorSelfie).lowercase())
        tiles["Settings"]?.show(false, "Looks folder", !busy)
        shutter.video = videoMode
        shutter.recording = busy
        shutter.contentDescription = if (mode.turns) (if (busy) "Finish turn" else "Start turn") else if (!videoMode) "Take photo" else if (busy) "Stop recording" else "Start recording"
        for (v in modeTabs.values + flipBtn) {
            v.isEnabled = !busy
            v.alpha = if (busy) 0.35f else 1f
        }
        thumb.isEnabled = !busy
        // These modes belong to the back camera.
        flipBtn.visibility = if (mode.turns || mode == Mode.MACRO || mode == Mode.SLOW) View.INVISIBLE else View.VISIBLE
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
        private val SHAPES = listOf("Full", "4:3", "16:9", "1:1")
        private const val NIGHT_SHOTS = 5
        private const val WIDE_SHOTS = 4
        private val LAPSE_SPEEDS = listOf(2, 5, 10, 15, 30, 60)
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
