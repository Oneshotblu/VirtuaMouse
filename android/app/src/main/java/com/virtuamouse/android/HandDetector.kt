package com.virtuamouse.android

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.components.containers.Category
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import com.virtuamouse.android.gesture.HandFrame
import com.virtuamouse.android.gesture.Landmark
import com.google.mediapipe.tasks.components.containers.Landmark as MpWorldLandmark
import java.nio.ByteBuffer

/**
 * The hand tracker behind the hand-gesture screen. The screen only knows this small interface, so the Robolectric
 * tests (no native MediaPipe on the JVM) plug in a fake through [HandDetectors.factory].
 */
interface HandDetector {
    /** "GPU" or "CPU" (diagnostics). */
    val backend: String

    /**
     * Hands one frame to the tracker: [rgba] = a direct buffer of exactly width * height * 4 RGBA bytes (no Bitmap in
     * between). The result arrives later on [HandDetectorListener]. The pixels are copied before this returns, so the
     * caller may reuse the buffer for the next frame. [timestampMs] must strictly increase.
     */
    fun detect(rgba: ByteBuffer, width: Int, height: Int, rotationDegrees: Int, timestampMs: Long)

    fun close()
}

interface HandDetectorListener {
    /**
     * One processed frame. [frames] is empty when no hand was found. [imageAspect] = width / height of the UPRIGHT
     * (rotated) image the landmarks refer to; [timestampMs] is the value given to [HandDetector.detect].
     * Called on a tracker thread.
     */
    fun onResult(frames: List<HandFrame>, imageAspect: Float, timestampMs: Long)

    /** The tracker reported an error while running (called on a tracker thread). */
    fun onError(message: String)
}

fun interface HandDetectorFactory {
    /** Creates a ready detector for 1 or 2 hands (slow: call off the main thread). Throws [HandDetectorException] with a user-readable message. */
    @Throws(HandDetectorException::class)
    fun create(context: Context, listener: HandDetectorListener, allowGpu: Boolean, numHands: Int): HandDetector
}

class HandDetectorException(message: String, cause: Throwable? = null) : Exception(message, cause)

object HandDetectors {
    /** Replaced by the unit tests with a fake. */
    @Volatile
    var factory: HandDetectorFactory = MediaPipeHandDetector.Factory
}

/** Converts a MediaPipe result into the engine's [HandFrame]s. Pure data mapping, JVM-testable. */
object HandResultMapper {
    const val JOINTS = 21

    /**
     * The label is used as MediaPipe reports it: on the real phone (Galaxy S25+) it is the person's real hand
     * ("Left" or "Right"); swapping it, as the first version did, inverted the left/right choice.
     */
    fun realHand(mediapipeLabel: String?): String? = when (mediapipeLabel) {
        "Left" -> "Left"
        "Right" -> "Right"
        else -> null
    }

    /** Every hand of the result (a broken one is skipped). */
    fun toFrames(
        timestampMs: Long,
        landmarks: List<List<NormalizedLandmark>>,
        worldLandmarks: List<List<MpWorldLandmark>>,
        handedness: List<List<Category>>,
    ): List<HandFrame> = landmarks.indices.mapNotNull { frameAt(it, timestampMs, landmarks, worldLandmarks, handedness) }

    private fun frameAt(
        i: Int,
        timestampMs: Long,
        landmarks: List<List<NormalizedLandmark>>,
        worldLandmarks: List<List<MpWorldLandmark>>,
        handedness: List<List<Category>>,
    ): HandFrame? {
        val image = landmarks.getOrNull(i)
        if (image == null || image.size < JOINTS) return null
        val world = worldLandmarks.getOrNull(i)?.takeIf { it.size >= JOINTS }
        val category = handedness.getOrNull(i)?.firstOrNull()
        return HandFrame(
            timestampMs = timestampMs,
            image = image.take(JOINTS).map { Landmark(it.x(), it.y(), it.z()) },
            world = world?.take(JOINTS)?.map { Landmark(it.x(), it.y(), it.z()) },
            handedness = realHand(category?.categoryName()),
            score = category?.score() ?: 0f,
        )
    }

    fun toFrames(result: HandLandmarkerResult): List<HandFrame> =
        toFrames(result.timestampMs(), result.landmarks(), result.worldLandmarks(), result.handedness())
}

/** MediaPipe Tasks Vision HandLandmarker in LIVE_STREAM mode: 1 or 2 hands, GPU delegate with CPU fallback. */
class MediaPipeHandDetector private constructor(
    private val landmarker: HandLandmarker,
    override val backend: String,
    private val aspectHolder: AspectHolder,
) : HandDetector {

    /** The result callback needs the aspect of the frame it belongs to; the latest frame's value is close enough. */
    class AspectHolder {
        @Volatile var aspect: Float = 3f / 4f
    }

    private val processing = HashMap<Int, ImageProcessingOptions>()

    override fun detect(rgba: ByteBuffer, width: Int, height: Int, rotationDegrees: Int, timestampMs: Long) {
        val quarter = ((rotationDegrees % 360) + 360) % 360
        aspectHolder.aspect = if (quarter == 90 || quarter == 270) height.toFloat() / width else width.toFloat() / height
        val options = processing.getOrPut(quarter) {
            ImageProcessingOptions.builder().setRotationDegrees(quarter).build()
        }
        landmarker.detectAsync(ByteBufferImageBuilder(rgba, width, height, MPImage.IMAGE_FORMAT_RGBA).build(), options, timestampMs)
    }

    override fun close() {
        try {
            landmarker.close()
        } catch (e: Exception) {
            Log.w(TAG, "close failed", e)
        }
    }

    object Factory : HandDetectorFactory {
        override fun create(context: Context, listener: HandDetectorListener, allowGpu: Boolean, numHands: Int): HandDetector {
            if (Build.VERSION.SDK_INT < MIN_SDK) {
                throw HandDetectorException("Hand gestures need Android 9 or newer. Use the Touchpad or Motion sensors mode in Settings.")
            }
            val app = context.applicationContext
            try {
                app.assets.open(MODEL_ASSET).close()
            } catch (e: Exception) {
                throw HandDetectorException("The hand model ($MODEL_ASSET) is missing from the app. Reinstall VirtuaMouse.", e)
            }
            val holder = AspectHolder()
            var failure: Throwable? = null
            val delegates = if (allowGpu) listOf(Delegate.GPU, Delegate.CPU) else listOf(Delegate.CPU)
            for (delegate in delegates) {
                try {
                    val landmarker = HandLandmarker.createFromOptions(app, options(delegate, holder, listener, numHands))
                    return MediaPipeHandDetector(landmarker, if (delegate == Delegate.GPU) "GPU" else "CPU", holder)
                } catch (t: Throwable) {
                    // GPU may be unsupported or fail to compile: fall through to CPU. Native-load errors are Errors, not Exceptions.
                    Log.w(TAG, "HandLandmarker with $delegate failed", t)
                    failure = t
                }
            }
            throw HandDetectorException("Could not start the hand tracker on this phone (${failure?.javaClass?.simpleName ?: "unknown error"}).", failure)
        }

        private fun options(delegate: Delegate, holder: AspectHolder, listener: HandDetectorListener, numHands: Int): HandLandmarker.HandLandmarkerOptions =
            HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).setDelegate(delegate).build())
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(numHands.coerceIn(1, 2))
                // Slightly below the 0.5 default for presence / tracking: the tracker keeps following the hand instead of
                // running the (slow) palm detector again; the detection threshold stays, so no phantom hands appear.
                .setMinHandDetectionConfidence(0.5f)
                .setMinHandPresenceConfidence(0.4f)
                .setMinTrackingConfidence(0.4f)
                .setResultListener { result, _ ->
                    listener.onResult(HandResultMapper.toFrames(result), holder.aspect, result.timestampMs())
                }
                .setErrorListener { error -> listener.onError(error.message ?: "Hand tracker error") }
                .build()
    }

    companion object {
        const val MODEL_ASSET = "hand_landmarker.task"
        private const val MIN_SDK = 28
        private const val TAG = "HandDetector"
    }
}
