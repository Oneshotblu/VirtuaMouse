package com.virtuamouse.android

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import com.virtuamouse.android.gesture.Landmark
import java.nio.ByteBuffer

/** One face found in one frame: 478 landmarks (with irises) of the upright picture, and the yaw if the model gave one. */
class FaceFrame(val timestampMs: Long, val landmarks: List<Landmark>, val yawRad: Float?)

/**
 * The face tracker behind the head-tracking screen. The screen only knows this small interface, so the Robolectric tests
 * (no native MediaPipe on the JVM) plug in a fake through [FaceTrackers.factory].
 */
interface FaceTracker {
    /** "GPU" or "CPU" (diagnostics). */
    val backend: String

    /**
     * Hands one frame to the tracker: [rgba] = a direct buffer of exactly width * height * 4 RGBA bytes. The result
     * arrives later on [FaceTrackerListener]. [rotationDegrees] turns the picture upright; [timestampMs] must strictly increase.
     */
    fun detect(rgba: ByteBuffer, width: Int, height: Int, rotationDegrees: Int, timestampMs: Long)

    fun close()
}

interface FaceTrackerListener {
    /** One processed frame; [face] is null when no face was found. Called on a tracker thread. */
    fun onResult(face: FaceFrame?, timestampMs: Long)

    /** The tracker reported an error while running (called on a tracker thread). */
    fun onError(message: String)
}

fun interface FaceTrackerFactory {
    /** Creates a ready tracker (slow: call off the main thread). Throws [FaceTrackerException] with a user-readable message. */
    @Throws(FaceTrackerException::class)
    fun create(context: Context, listener: FaceTrackerListener, allowGpu: Boolean): FaceTracker
}

class FaceTrackerException(message: String, cause: Throwable? = null) : Exception(message, cause)

object FaceTrackers {
    /** Replaced by the unit tests with a fake. */
    @Volatile
    var factory: FaceTrackerFactory = MediaPipeFaceTracker.Factory
}

/** MediaPipe Tasks Vision FaceLandmarker in LIVE_STREAM mode: one face, GPU delegate with CPU fallback. */
class MediaPipeFaceTracker private constructor(
    private val landmarker: FaceLandmarker,
    override val backend: String,
) : FaceTracker {

    private val processing = HashMap<Int, ImageProcessingOptions>()

    override fun detect(rgba: ByteBuffer, width: Int, height: Int, rotationDegrees: Int, timestampMs: Long) {
        val quarter = ((rotationDegrees % 360) + 360) % 360
        val options = processing.getOrPut(quarter) { ImageProcessingOptions.builder().setRotationDegrees(quarter).build() }
        landmarker.detectAsync(ByteBufferImageBuilder(rgba, width, height, MPImage.IMAGE_FORMAT_RGBA).build(), options, timestampMs)
    }

    override fun close() {
        try {
            landmarker.close()
        } catch (e: Exception) {
            Log.w(TAG, "close failed", e)
        }
    }

    object Factory : FaceTrackerFactory {
        override fun create(context: Context, listener: FaceTrackerListener, allowGpu: Boolean): FaceTracker {
            if (Build.VERSION.SDK_INT < MIN_SDK) {
                throw FaceTrackerException("Head tracking needs Android 9 or newer.")
            }
            val app = context.applicationContext
            try {
                app.assets.open(MODEL_ASSET).close()
            } catch (e: Exception) {
                throw FaceTrackerException("The face model ($MODEL_ASSET) is missing from the app. Reinstall VirtuaMouse.", e)
            }
            var failure: Throwable? = null
            val delegates = if (allowGpu) listOf(Delegate.GPU, Delegate.CPU) else listOf(Delegate.CPU)
            for (delegate in delegates) {
                try {
                    return MediaPipeFaceTracker(FaceLandmarker.createFromOptions(app, options(delegate, listener)), if (delegate == Delegate.GPU) "GPU" else "CPU")
                } catch (t: Throwable) {
                    // GPU may be unsupported or fail to compile: fall through to CPU. Native-load errors are Errors, not Exceptions.
                    Log.w(TAG, "FaceLandmarker with $delegate failed", t)
                    failure = t
                }
            }
            throw FaceTrackerException("Could not start the face tracker on this phone (${failure?.javaClass?.simpleName ?: "unknown error"}).", failure)
        }

        private fun options(delegate: Delegate, listener: FaceTrackerListener): FaceLandmarker.FaceLandmarkerOptions =
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).setDelegate(delegate).build())
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(1)
                .setMinFaceDetectionConfidence(0.5f)
                .setMinFacePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setOutputFaceBlendshapes(false)
                .setOutputFacialTransformationMatrixes(true)
                .setResultListener { result, _ -> listener.onResult(frameOf(result), result.timestampMs()) }
                .setErrorListener { error -> listener.onError(error.message ?: "Face tracker error") }
                .build()

        /** The first face of a result, or null. */
        fun frameOf(result: FaceLandmarkerResult): FaceFrame? {
            val points: List<NormalizedLandmark> = result.faceLandmarks().firstOrNull() ?: return null
            val matrix = result.facialTransformationMatrixes().orElse(emptyList()).firstOrNull()
            return FaceFrame(
                result.timestampMs(),
                points.map { Landmark(it.x(), it.y(), it.z()) },
                HeadPoseMath.yawFromMatrix(matrix),
            )
        }
    }

    companion object {
        const val MODEL_ASSET = "face_landmarker.task"
        private const val MIN_SDK = 28
        private const val TAG = "FaceTracker"
    }
}
