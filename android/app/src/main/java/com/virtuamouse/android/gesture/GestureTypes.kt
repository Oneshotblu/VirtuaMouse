package com.virtuamouse.android.gesture

/** One hand joint. Image landmarks: normalised 0..1 (x right, y down). World landmarks: metres. */
data class Landmark(val x: Float, val y: Float, val z: Float)

/** One detected hand in one camera frame (21 MediaPipe joints, wrist = 0). */
class HandFrame(
    val timestampMs: Long,
    val image: List<Landmark>,
    val world: List<Landmark>?,
    val handedness: String?,
    val score: Float,
)

enum class Pose { NONE, OPEN_PALM, INDEX, INDEX_MIDDLE, INDEX_PINKY, FIST, OTHER }

enum class HandPref { ANY, LEFT, RIGHT }

/** What the engine has just done besides moving: shown on the screen for a moment. */
enum class Special { NONE, CLICK, DOUBLE_CLICK, RIGHT_CLICK, MINIMIZE }

/** What the distance between two pinching hands controls on the PC. */
enum class TwoHandTarget { ZOOM, SCROLL, HSCROLL }

data class GestureConfig(
    val moveEnabled: Boolean = true,
    val leftClickEnabled: Boolean = true,
    val rightClickEnabled: Boolean = true,
    val dragEnabled: Boolean = true,
    val sensitivity: Float = 1.0f, // 0.3..3
    val smoothing: Float = 0.5f, // 0..1
    val holdMs: Int = 90, // 40..250
    val mirrorX: Boolean = true,
    val invertY: Boolean = false,
    val hand: HandPref = HandPref.ANY,
    val pinchClickEnabled: Boolean = true, // thumb + index pinch = left button: released before 500 ms = click, moving while closed = drag
    val pinchRightClickEnabled: Boolean = true, // thumb + index pinch closed and still for 500 ms = right click
    val doublePinchMs: Int = 400, // 200..800: two pinch clicks this close = double click
    val twoHandPinchEnabled: Boolean = true, // both hands pinching: the distance between them zooms / scrolls
    val twoHandTarget: TwoHandTarget = TwoHandTarget.ZOOM,
    val thumbsMinimizeEnabled: Boolean = true, // two hands, thumb tips together = minimize the PC's foreground window
    val imageAspect: Float = 4f / 3f, // width/height of the analysed image, to make x/y distances isotropic
)

interface GestureSink {
    fun move(dx: Int, dy: Int)

    /** button: 0 = left, 1 = right. */
    fun button(button: Int, down: Boolean)

    /** One fixed PC window action (1 = minimize the foreground window). */
    fun windowAction(action: Int) {}

    /** Wheel units (120 = one notch); positive = up / right. */
    fun scroll(vertical: Int, horizontal: Int) {}

    /** Ctrl + wheel units (120 = one notch); positive = zoom in. */
    fun zoom(delta: Int) {}
}

data class EngineState(
    val rawPose: Pose,
    val stablePose: Pose,
    val dragging: Boolean,
    val handVisible: Boolean,
    /** thumb..pinky extension 0..1 */
    val fingerScores: FloatArray,
    /** "Move", "Left click", ... */
    val label: String,
    /** A pinch click or the two-thumbs minimize, while it is on show. */
    val special: Special = Special.NONE,
    /** Index (in the list given to the engine) of the hand that moves the cursor; -1 = none. */
    val primaryIndex: Int = 0,
    /** Set while both hands pinch: what their distance controls. */
    val twoHand: TwoHandTarget? = null,
)
