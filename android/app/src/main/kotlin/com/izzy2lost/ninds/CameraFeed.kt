package com.izzy2lost.ninds

import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The DSi's cameras seen through the device's own: while the game has one on
 * ([NativeLib.nativeCameraWanted]), the matching camera here runs, the outer DSi
 * camera on the back one and the inner on the front, and each picture goes to the
 * core ([NativeLib.nativeCameraFrame]). Off again once the game turns its camera off.
 * Bound to the activity's lifecycle, so it also stops while the activity is in the background.
 */
class CameraFeed(private val activity: androidx.appcompat.app.AppCompatActivity) {
    private var provider: ProcessCameraProvider? = null
    private var providerAsked = false
    private var analysis: ImageAnalysis? = null
    private var executor: ExecutorService? = null
    /** The DSi camera being fed: -1 none, 0 outer, 1 inner. */
    private var feeding = -1
    @Volatile private var unavailable = false

    /** Follows the game: [wanted] is the DSi camera it has on (-1 none). Call from the UI thread. */
    fun update(wanted: Int) {
        if (wanted == feeding || unavailable) return
        stop()
        if (wanted < 0) return
        val p = provider
        if (p == null) {
            if (!providerAsked) {
                providerAsked = true
                val future = ProcessCameraProvider.getInstance(activity)
                future.addListener({
                    provider = try { future.get() } catch (e: Exception) {
                        Log.w(TAG, "no camera provider", e); unavailable = true; null
                    }
                }, ContextCompat.getMainExecutor(activity))
            }
            return   // the next poll binds, once the provider is in
        }
        val selector = pick(p, wanted) ?: run { Log.i(TAG, "no camera for DSi camera $wanted"); unavailable = true; return }
        val exec = Executors.newSingleThreadExecutor()
        val use = ImageAnalysis.Builder()
            // The DSi sensor's own 640x480; the core crops whatever comes to 4:3.
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build())
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setTargetRotation(activity.display?.rotation ?: Surface.ROTATION_0)
            .build()
        val which = wanted
        use.setAnalyzer(exec) { image -> send(which, image) }
        try {
            p.bindToLifecycle(activity as LifecycleOwner, selector, use)
        } catch (e: Exception) {
            Log.w(TAG, "cannot open the camera for DSi camera $wanted", e)
            exec.shutdown()
            unavailable = true
            return
        }
        analysis = use
        executor = exec
        feeding = wanted
        Log.i(TAG, "feeding DSi camera $wanted")
    }

    /** The display turned: pictures stay upright. */
    fun setRotation(rotation: Int) { analysis?.targetRotation = rotation }

    fun stop() {
        val use = analysis ?: return
        use.clearAnalyzer()
        provider?.unbind(use)
        executor?.shutdown()
        analysis = null
        executor = null
        feeding = -1
    }

    /** The other side's camera when this side has none (a tablet with only a front camera). */
    private fun pick(p: ProcessCameraProvider, wanted: Int): CameraSelector? {
        val first = if (wanted == 0) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val second = if (wanted == 0) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        return listOf(first, second).firstOrNull { runCatching { p.hasCamera(it) }.getOrDefault(false) }
    }

    private fun send(which: Int, image: ImageProxy) {
        image.use {
            val planes = it.planes
            if (planes.size < 3) return
            NativeLib.nativeCameraFrame(which, planes[0].buffer, planes[1].buffer, planes[2].buffer, it.width, it.height,
                planes[0].rowStride, planes[1].rowStride, planes[1].pixelStride, it.imageInfo.rotationDegrees)
        }
    }

    private companion object { const val TAG = "NinDS-camera" }
}
