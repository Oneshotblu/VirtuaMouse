package com.virtuamouse.android

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows.shadowOf

/** Shared Robolectric helpers: clean singletons, fake permissions / features, view-tree walking. */
object TestEnv {

    fun app(): Application = ApplicationProvider.getApplicationContext()

    fun reset(grantNotifications: Boolean = false) {
        FakeAndroidKeyStore.install()
        WarmTrackers.clear() // a tracker parked by an earlier test must not leak into this one
        // Singletons keep a Context and worker threads: start every test from a clean slate.
        clearStatic(ConnectionManager::class.java, "instance")
        clearStatic(SecureStore::class.java, "instance")
        resetStatic(ConnectionService::class.java, "running", false)
        resetStatic(ConnectionService::class.java, "startRequested", false)
        clearStatic(ConnectionService::class.java, "lastTitle")
        val app = app()
        DiagLog.init(app)
        DiagLog.clear()
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA, Manifest.permission.BLUETOOTH_CONNECT)
        if (grantNotifications) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_FRONT, true)
        // Unit tests never talk to GitHub: a MainActivity start must not open a network connection here.
        UpdateStore(app).checkAutomatically = false
    }

    private fun clearStatic(type: Class<*>, name: String) {
        val field = type.getDeclaredField(name)
        field.isAccessible = true
        field.set(null, null)
    }

    private fun resetStatic(type: Class<*>, name: String, value: Boolean) {
        val field = type.getDeclaredField(name)
        field.isAccessible = true
        field.setBoolean(null, value)
    }

    /** Pushes a state into the singleton ConnectionManager (its setState is private). */
    fun pushState(state: ConnectionState) {
        val manager = ConnectionManager.get(app())
        val method = ConnectionManager::class.java.getDeclaredMethod("setState", ConnectionState::class.java)
        method.isAccessible = true
        method.invoke(manager, state)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
    }

    fun allViews(view: View): List<View> {
        val out = ArrayList<View>()
        fun walk(v: View) {
            out.add(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(view)
        return out
    }

    fun View.hasOwnText(text: String): Boolean = this is TextView && this.text.toString() == text

    fun View.hasText(text: String): Boolean = allViews(this).any { it.hasOwnText(text) }
}
