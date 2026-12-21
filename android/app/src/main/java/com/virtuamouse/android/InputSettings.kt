package com.virtuamouse.android

import android.content.Context
import com.virtuamouse.android.gesture.GestureConfig
import com.virtuamouse.android.gesture.HandPref
import com.virtuamouse.android.gesture.TwoHandTarget

/** How the phone turns gestures into pointer movement. */
enum class InputMode { TOUCHPAD, MOTION, MINORITY_REPORT }

/** Visible name of a mode ([R.string.mode_*]), the same on every screen. */
fun InputMode.label(context: Context): String = context.getString(
    when (this) {
        InputMode.TOUCHPAD -> R.string.mode_touchpad
        InputMode.MOTION -> R.string.mode_motion
        InputMode.MINORITY_REPORT -> R.string.mode_minority_report
    }
)

/** How the motion-sensor mode steers the pointer. */
enum class MotionStyle { AIR_POINTER, TILT }

/** Touchpad screen: where the Left / wheel / Right buttons sit. */
enum class ButtonsPosition { BOTTOM, LEFT }

/**
 * User options for the pointer modes, stored in the plain SharedPreferences file
 * "input_settings". Values are clamped to their documented ranges on write, so a
 * corrupted or hand-edited value can never reach the mouse math.
 */
class InputSettings(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        // 1.0.3 stored one camera mode with a style; the hand-gesture style is now its own mode.
        if (!prefs.getBoolean(KEY_MIGRATED_R9, false)) {
            val wasHandGestures = prefs.getString(KEY_CAMERA_STYLE, null) != "DESK"
            val editor = prefs.edit().putBoolean(KEY_MIGRATED_R9, true)
            if (wasHandGestures && prefs.getString(KEY_MODE, null) == "CAMERA") {
                editor.putString(KEY_MODE, InputMode.MINORITY_REPORT.name)
            }
            editor.apply()
        }
        // 1.0.18 removed the Camera mouse: its options go, and a phone that had it selected falls back to the touchpad.
        if (!prefs.getBoolean(KEY_MIGRATED_S22, false)) {
            val editor = prefs.edit().putBoolean(KEY_MIGRATED_S22, true).remove(KEY_CAMERA_STYLE)
            for (key in REMOVED_CAMERA_MOUSE_KEYS) editor.remove(key)
            if (prefs.getString(KEY_MODE, null) == "CAMERA") editor.remove(KEY_MODE)
            editor.apply()
        }
        // 1.0.19 removed the options of the index-finger click and the index + middle click: a phone that had switched one off
        // gets the default (on) back, and the old values are cleaned out once.
        if (!prefs.getBoolean(KEY_MIGRATED_S23, false)) {
            val editor = prefs.edit().putBoolean(KEY_MIGRATED_S23, true)
            for (key in REMOVED_FINGER_CLICK_KEYS) editor.remove(key)
            editor.apply()
        }
    }

    var mode: InputMode
        get() = parseMode(prefs.getString(KEY_MODE, null))
        set(value) = prefs.edit().putString(KEY_MODE, value.name).apply()

    /** SpaceView screen: send the head position (HEAD_POSE). On by default, remembered between launches. */
    var spaceViewHead: Boolean
        get() = prefs.getBoolean(KEY_SPACEVIEW_HEAD, true)
        set(value) = prefs.edit().putBoolean(KEY_SPACEVIEW_HEAD, value).apply()

    /** SpaceView screen: send the hands (HAND_FRAME). On by default, remembered between launches. */
    var spaceViewHands: Boolean
        get() = prefs.getBoolean(KEY_SPACEVIEW_HANDS, true)
        set(value) = prefs.edit().putBoolean(KEY_SPACEVIEW_HANDS, value).apply()

    /** Touchpad speed, a multiplier of the built-in gain. Range 0.5..2, default 1. */
    var touchpadSpeed: Float
        get() = prefs.getFloat(KEY_TOUCHPAD_SPEED, DEFAULT_TOUCHPAD_SPEED).coerceIn(MIN_TOUCHPAD_SPEED, MAX_TOUCHPAD_SPEED)
        set(value) = prefs.edit()
            .putFloat(KEY_TOUCHPAD_SPEED, value.coerceIn(MIN_TOUCHPAD_SPEED, MAX_TOUCHPAD_SPEED))
            .apply()

    /** Touchpad screen: the three mouse buttons under the pad (default) or in a column on its left. */
    var buttonsPosition: ButtonsPosition
        get() = ButtonsPosition.entries.firstOrNull { it.name == prefs.getString(KEY_BUTTONS_POSITION, null) }
            ?: ButtonsPosition.BOTTOM
        set(value) = prefs.edit().putString(KEY_BUTTONS_POSITION, value.name).apply()

    /** On-screen keyboard layout of the touchpad screen. */
    var keyboardLayout: KeyboardLayoutId
        get() = KeyboardLayoutId.entries.firstOrNull { it.name == prefs.getString(KEY_KEYBOARD_LAYOUT, null) }
            ?: KeyboardLayoutId.ITA
        set(value) = prefs.edit().putString(KEY_KEYBOARD_LAYOUT, value.name).apply()

    // ---- Hand gestures (defaults mirror GestureConfig). The index-finger click and the index + middle click have no option:
    // they always work as the defaults say.

    var gestureMoveEnabled: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_MOVE, DEFAULT_GESTURE.moveEnabled)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_MOVE, value).apply()

    var gestureDragEnabled: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_DRAG, DEFAULT_GESTURE.dragEnabled)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_DRAG, value).apply()

    /** Hand-gesture cursor gain. Range 0.3..3. */
    var gestureSensitivity: Float
        get() = prefs.getFloat(KEY_GESTURE_SENSITIVITY, DEFAULT_GESTURE.sensitivity)
            .coerceIn(MIN_GESTURE_SENSITIVITY, MAX_GESTURE_SENSITIVITY)
        set(value) = prefs.edit()
            .putFloat(KEY_GESTURE_SENSITIVITY, value.coerceIn(MIN_GESTURE_SENSITIVITY, MAX_GESTURE_SENSITIVITY))
            .apply()

    /** Hand-gesture cursor smoothing, 0 = raw, 1 = very smooth. Range 0..1. */
    var gestureSmoothing: Float
        get() = prefs.getFloat(KEY_GESTURE_SMOOTHING, DEFAULT_GESTURE.smoothing).coerceIn(0f, 1f)
        set(value) = prefs.edit().putFloat(KEY_GESTURE_SMOOTHING, value.coerceIn(0f, 1f)).apply()

    /** How long a pose must be held before it counts (ms). Range 40..250. */
    var gestureHoldMs: Int
        get() = prefs.getInt(KEY_GESTURE_HOLD_MS, DEFAULT_GESTURE.holdMs)
            .coerceIn(MIN_GESTURE_HOLD_MS, MAX_GESTURE_HOLD_MS)
        set(value) = prefs.edit()
            .putInt(KEY_GESTURE_HOLD_MS, value.coerceIn(MIN_GESTURE_HOLD_MS, MAX_GESTURE_HOLD_MS))
            .apply()

    var gestureMirrorX: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_MIRROR_X, DEFAULT_GESTURE.mirrorX)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_MIRROR_X, value).apply()

    var gestureInvertY: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_INVERT_Y, DEFAULT_GESTURE.invertY)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_INVERT_Y, value).apply()

    var gestureHand: HandPref
        get() = HandPref.entries.firstOrNull { it.name == prefs.getString(KEY_GESTURE_HAND, null) }
            ?: DEFAULT_GESTURE.hand
        set(value) = prefs.edit().putString(KEY_GESTURE_HAND, value.name).apply()

    /** Thumb + index pinch = the left button: let go before 500 ms = click (twice = double click), move while closed = drag. On by default. */
    var gesturePinchClickEnabled: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_PINCH, DEFAULT_GESTURE.pinchClickEnabled)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_PINCH, value).apply()

    /** Thumb + index pinch closed and still for 500 ms = right click. On by default. */
    var gesturePinchRightClickEnabled: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_PINCH_RIGHT, DEFAULT_GESTURE.pinchRightClickEnabled)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_PINCH_RIGHT, value).apply()

    /** Two pinch clicks within this time = double click (ms). Range 200..800. */
    var gestureDoublePinchMs: Int
        get() = prefs.getInt(KEY_GESTURE_DOUBLE_PINCH_MS, DEFAULT_GESTURE.doublePinchMs)
            .coerceIn(MIN_DOUBLE_PINCH_MS, MAX_DOUBLE_PINCH_MS)
        set(value) = prefs.edit()
            .putInt(KEY_GESTURE_DOUBLE_PINCH_MS, value.coerceIn(MIN_DOUBLE_PINCH_MS, MAX_DOUBLE_PINCH_MS))
            .apply()

    /** Both hands pinching: the distance between them zooms / scrolls (needs the tracker to look for two hands). On by default. */
    var gestureTwoHandPinchEnabled: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_TWO_HAND, DEFAULT_GESTURE.twoHandPinchEnabled)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_TWO_HAND, value).apply()

    /** What the two-hand pinch controls: zoom (Ctrl + wheel), scroll or horizontal scroll. */
    var gestureTwoHandTarget: TwoHandTarget
        get() = TwoHandTarget.entries.firstOrNull { it.name == prefs.getString(KEY_GESTURE_TWO_HAND_TARGET, null) }
            ?: DEFAULT_GESTURE.twoHandTarget
        set(value) = prefs.edit().putString(KEY_GESTURE_TWO_HAND_TARGET, value.name).apply()

    /** Two hands, thumb tips together = minimize the PC window (needs the tracker to look for two hands). On by default. */
    var gestureThumbsMinimizeEnabled: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_THUMBS, DEFAULT_GESTURE.thumbsMinimizeEnabled)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_THUMBS, value).apply()

    /** Show the camera picture under the hand skeleton. OFF = skeleton only, and the camera preview is not even bound. */
    var gestureShowCamera: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_SHOW_CAMERA, true)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_SHOW_CAMERA, value).apply()

    /** True once the first-use tips of the hand-gesture screen were dismissed. */
    var gestureTipsSeen: Boolean
        get() = prefs.getBoolean(KEY_GESTURE_TIPS_SEEN, false)
        set(value) = prefs.edit().putBoolean(KEY_GESTURE_TIPS_SEEN, value).apply()

    /** All hand-gesture options as an engine configuration ([imageAspect] = width / height of the analysed image). */
    fun gestureConfig(imageAspect: Float = DEFAULT_GESTURE.imageAspect): GestureConfig = GestureConfig(
        moveEnabled = gestureMoveEnabled,
        dragEnabled = gestureDragEnabled,
        sensitivity = gestureSensitivity,
        smoothing = gestureSmoothing,
        holdMs = gestureHoldMs,
        mirrorX = gestureMirrorX,
        invertY = gestureInvertY,
        hand = gestureHand,
        pinchClickEnabled = gesturePinchClickEnabled,
        pinchRightClickEnabled = gesturePinchRightClickEnabled,
        doublePinchMs = gestureDoublePinchMs,
        twoHandPinchEnabled = gestureTwoHandPinchEnabled,
        twoHandTarget = gestureTwoHandTarget,
        thumbsMinimizeEnabled = gestureThumbsMinimizeEnabled,
        imageAspect = imageAspect,
    )

    var motionStyle: MotionStyle
        get() = parseMotionStyle(prefs.getString(KEY_MOTION_STYLE, null))
        set(value) = prefs.edit().putString(KEY_MOTION_STYLE, value.name).apply()

    /** Gain of the motion mode. Range 0.5..6. */
    var motionSensitivity: Float
        get() = prefs.getFloat(KEY_MOTION_SENSITIVITY, DEFAULT_MOTION_SENSITIVITY)
            .coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
        set(value) = prefs.edit()
            .putFloat(KEY_MOTION_SENSITIVITY, value.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY))
            .apply()

    /** Movement ignored below this fraction of the full-scale speed. Range 0..1. */
    var motionDeadZone: Float
        get() = prefs.getFloat(KEY_MOTION_DEAD_ZONE, DEFAULT_MOTION_DEAD_ZONE)
            .coerceIn(MIN_DEAD_ZONE, MAX_DEAD_ZONE)
        set(value) = prefs.edit()
            .putFloat(KEY_MOTION_DEAD_ZONE, value.coerceIn(MIN_DEAD_ZONE, MAX_DEAD_ZONE))
            .apply()

    /** Exponential smoothing factor, 0 = none, 0.9 = very smooth. Range 0..0.9. */
    var motionSmoothing: Float
        get() = prefs.getFloat(KEY_MOTION_SMOOTHING, DEFAULT_MOTION_SMOOTHING)
            .coerceIn(MIN_SMOOTHING, MAX_SMOOTHING)
        set(value) = prefs.edit()
            .putFloat(KEY_MOTION_SMOOTHING, value.coerceIn(MIN_SMOOTHING, MAX_SMOOTHING))
            .apply()

    /** True: the pointer only moves while the "Hold to move" area is pressed. */
    var motionHoldToMove: Boolean
        get() = prefs.getBoolean(KEY_MOTION_HOLD_TO_MOVE, true)
        set(value) = prefs.edit().putBoolean(KEY_MOTION_HOLD_TO_MOVE, value).apply()

    var motionInvertY: Boolean
        get() = prefs.getBoolean(KEY_MOTION_INVERT_Y, false)
        set(value) = prefs.edit().putBoolean(KEY_MOTION_INVERT_Y, value).apply()

    private fun parseMode(raw: String?): InputMode =
        InputMode.entries.firstOrNull { it.name == raw } ?: InputMode.TOUCHPAD

    private fun parseMotionStyle(raw: String?): MotionStyle =
        MotionStyle.entries.firstOrNull { it.name == raw } ?: MotionStyle.AIR_POINTER

    companion object {
        const val PREFS_NAME = "input_settings"

        const val MIN_TOUCHPAD_SPEED = 0.5f
        const val MAX_TOUCHPAD_SPEED = 2f
        const val DEFAULT_TOUCHPAD_SPEED = 1f

        const val MIN_SENSITIVITY = 0.5f
        const val MAX_SENSITIVITY = 6f
        const val DEFAULT_MOTION_SENSITIVITY = 2.0f
        const val MIN_DEAD_ZONE = 0f
        const val MAX_DEAD_ZONE = 1f
        const val DEFAULT_MOTION_DEAD_ZONE = 0.15f
        const val MIN_SMOOTHING = 0f
        const val MAX_SMOOTHING = 0.9f
        const val DEFAULT_MOTION_SMOOTHING = 0.35f

        const val MIN_GESTURE_SENSITIVITY = 0.3f
        const val MAX_GESTURE_SENSITIVITY = 3f
        const val MIN_GESTURE_HOLD_MS = 40
        const val MAX_GESTURE_HOLD_MS = 250
        const val MIN_DOUBLE_PINCH_MS = 200
        const val MAX_DOUBLE_PINCH_MS = 800

        /** Single source of the defaults: whatever [GestureConfig] declares. */
        private val DEFAULT_GESTURE = GestureConfig()

        private const val KEY_MODE = "mode"
        private const val KEY_TOUCHPAD_SPEED = "touchpad_speed"
        private const val KEY_BUTTONS_POSITION = "buttons_position"
        private const val KEY_KEYBOARD_LAYOUT = "keyboard_layout"
        private const val KEY_CAMERA_STYLE = "camera_style"
        private const val KEY_MIGRATED_S22 = "migrated_s22"
        private const val KEY_MIGRATED_S23 = "migrated_s23"

        /** Options of the index-finger click and the index + middle click (removed in 1.0.19). */
        private val REMOVED_FINGER_CLICK_KEYS = listOf("gesture_left_click", "gesture_right_click")

        /** Preferences the Camera mouse (removed in 1.0.18) wrote: sensitivity, the three axis switches, the lens. */
        private val REMOVED_CAMERA_MOUSE_KEYS =
            listOf("camera_sensitivity", "camera_invert_x", "camera_invert_y", "camera_swap_axes", "camera_lens")
        private const val KEY_MIGRATED_R9 = "migrated_r9"
        private const val KEY_SPACEVIEW_HEAD = "spaceview_head"
        private const val KEY_SPACEVIEW_HANDS = "spaceview_hands"
        private const val KEY_GESTURE_MOVE = "gesture_move"
        private const val KEY_GESTURE_DRAG = "gesture_drag"
        private const val KEY_GESTURE_SENSITIVITY = "gesture_sensitivity"
        private const val KEY_GESTURE_SMOOTHING = "gesture_smoothing"
        private const val KEY_GESTURE_HOLD_MS = "gesture_hold_ms"
        private const val KEY_GESTURE_MIRROR_X = "gesture_mirror_x"
        private const val KEY_GESTURE_INVERT_Y = "gesture_invert_y"
        private const val KEY_GESTURE_HAND = "gesture_hand"
        private const val KEY_GESTURE_PINCH = "gesture_pinch_click"
        private const val KEY_GESTURE_SHOW_CAMERA = "gesture_show_camera"
        private const val KEY_GESTURE_PINCH_RIGHT = "gesture_pinch_right_click"
        private const val KEY_GESTURE_THUMBS = "gesture_thumbs_minimize"
        private const val KEY_GESTURE_DOUBLE_PINCH_MS = "gesture_double_pinch_ms"
        private const val KEY_GESTURE_TWO_HAND = "gesture_two_hand_pinch"
        private const val KEY_GESTURE_TWO_HAND_TARGET = "gesture_two_hand_target"
        private const val KEY_GESTURE_TIPS_SEEN = "gesture_tips_seen"
        private const val KEY_MOTION_STYLE = "motion_style"
        private const val KEY_MOTION_SENSITIVITY = "motion_sensitivity"
        private const val KEY_MOTION_DEAD_ZONE = "motion_dead_zone"
        private const val KEY_MOTION_SMOOTHING = "motion_smoothing"
        private const val KEY_MOTION_HOLD_TO_MOVE = "motion_hold_to_move"
        private const val KEY_MOTION_INVERT_Y = "motion_invert_y"
    }
}
