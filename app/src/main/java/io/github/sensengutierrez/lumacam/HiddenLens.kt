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
            val all = find(context, pretend)
            if (all.isEmpty()) return
            val plain = Camera2Config.defaultConfig()
            val factories = plain.getCameraFactoryProvider(null) ?: return
            val provider = CameraFactory.Provider { c, threads, limiter, timeout, config, specs ->
                val factory = factories.newInstance(c, threads, limiter, timeout, config, specs)
                // CameraX starts over when a camera cannot be set up; each time with fewer extra lenses.
                // First all of them, then only the widest, then none.
                val found = if (starts == 0) all else if (starts == 1) all.take(1) else emptyList()
                starts++
                if (found.isNotEmpty() && factory is Camera2CameraFactory) {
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

    /** Back lenses that are missing from the list, the ultrawide first. The others are often close-up lenses. */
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
        return (0..130).map(Int::toString).filter { it !in listed }.mapNotNull { id ->
            val c = traits(id) ?: return@mapNotNull null
            val abilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return@mapNotNull null
            val usable = back(c) && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in abilities &&
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) != null
            val ratio = (field(c) ?: return@mapNotNull null) / main
            if (usable) id to ratio else null
        }.sortedBy { if (it.second in 0.3f..0.85f) it.second else 9f }.take(3).map { it.first }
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
