package io.github.sensengutierrez.lumacam

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.Camera2Config
import androidx.camera.camera2.internal.Camera2CameraFactory
import androidx.camera.core.CameraIdentifier
import androidx.camera.core.CameraXConfig
import androidx.camera.core.impl.CameraFactory
import androidx.camera.core.impl.ConstantObservable
import androidx.camera.core.impl.Observable
import androidx.camera.lifecycle.ExperimentalCameraProviderConfiguration
import androidx.camera.lifecycle.ProcessCameraProvider
import kotlin.math.hypot

/**
 * Some phones (the Red Magic 5G for one) keep the ultrawide out of the official camera list although it answers by
 * number. CameraX only looks at the list, so this adds the lens to what CameraX works with.
 *
 * It reaches into CameraX classes that are not public API: check this file when changing the CameraX version.
 */
@SuppressLint("RestrictedApi")
object HiddenLens {
    /** IDs added beyond the official list. */
    var ids = emptySet<String>()
        private set
    private var installed = false
    private var starts = 0

    /** Call before the first use of the camera. [pretend] makes a listed camera count as hidden, for testing. */
    @OptIn(ExperimentalCameraProviderConfiguration::class)
    fun install(context: Context, pretend: String? = null) {
        if (installed) return
        installed = true
        try {
            val found = find(context, pretend)
            if (found.isEmpty()) return
            val plain = Camera2Config.defaultConfig()
            val factories = plain.getCameraFactoryProvider(null) ?: return
            val provider = CameraFactory.Provider { c, threads, limiter, timeout, config, specs ->
                val factory = factories.newInstance(c, threads, limiter, timeout, config, specs)
                // CameraX starts over when a camera cannot be set up; the second time goes without the extra lens.
                if (starts++ == 0 && factory is Camera2CameraFactory) {
                    val listed = factory.availableCameraIds.filter { it != pretend }
                    factory.onCameraIdsUpdated(listed + found)
                    ids = found.toSet()
                    Log.i("LumaCam", "cameras: ${factory.availableCameraIds}, added $found")
                    Extended(factory)
                } else {
                    ids = emptySet()
                    factory
                }
            }
            ProcessCameraProvider.configureInstance(
                CameraXConfig.Builder.fromConfig(plain).setCameraFactoryProvider(provider).build(),
            )
        } catch (e: Throwable) {
            Log.w("LumaCam", "hidden lens", e)
            ids = emptySet()
        }
    }

    /** The widest back lens that is missing from the list, if it is clearly wider than the main camera. */
    private fun find(context: Context, pretend: String?): List<String> {
        val m = context.getSystemService(CameraManager::class.java)
        val listed = m.cameraIdList.toList()
        if (pretend != null) return listOf(pretend).filter { it in listed }
        fun traits(id: String) = try {
            m.getCameraCharacteristics(id)
        } catch (e: Exception) {
            null
        }
        fun back(c: CameraCharacteristics) = c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK
        val main = listed.firstNotNullOfOrNull { id -> traits(id)?.takeIf(::back) }?.let(::field) ?: return emptyList()
        if (listed.any { id -> traits(id)?.takeIf(::back)?.let(::field)?.let { it / main < 0.85f } == true }) return emptyList()
        return (0..130).map(Int::toString).filter { it !in listed }.mapNotNull { id ->
            val c = traits(id) ?: return@mapNotNull null
            val abilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return@mapNotNull null
            val usable = back(c) && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in abilities &&
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) != null
            val ratio = (field(c) ?: return@mapNotNull null) / main
            if (usable && ratio in 0.3f..0.85f) id to ratio else null
        }.sortedBy { it.second }.take(1).map { it.first }
    }

    private fun field(c: CameraCharacteristics): Float? {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val diagonal = hypot(size.width, size.height)
        return if (diagonal > 0f) focal / diagonal else null
    }

    /** CameraX also watches the official list for changes and would drop the extra lens again; this keeps it. */
    private class Extended(private val inner: Camera2CameraFactory) : CameraFactory by inner {
        private val fixed: Observable<List<CameraIdentifier>> =
            ConstantObservable.withValue(inner.availableCameraIds.map { CameraIdentifier.create(it) })

        override fun getCameraPresenceSource() = fixed
        override fun shutdown() = inner.shutdown()
    }
}
