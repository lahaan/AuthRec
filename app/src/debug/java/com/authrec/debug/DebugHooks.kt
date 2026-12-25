package com.authrec.debug

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.EditText
import com.authrec.CameraActivity
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Debug builds only (this source set isn't in a release): the test hooks as a broadcast.
 *
 * `am start` pauses the app every time: a running clip ends and the camera opens anew. A broadcast
 * doesn't:
 *
 *     adb shell am broadcast -a com.authrec.DEBUG --es cmd rec      (any extras of CameraActivity.handleCommands)
 *     adb shell "am broadcast -a com.authrec.DEBUG --es do 'tap 1200 500; wait 300; swipe 2000 600 700 600 180'"
 *
 * The second is for phones that refuse adb's touches (Xiaomi, without "USB debugging (Security settings)"): the
 * app hands them to its own views itself, so they reach nothing but this app's windows. In px of the screen as it
 * stands: tap x y, hold x y ms, swipe x1 y1 x2 y2 ms, drag x1 y1 x2 y2 ms (slow at the end: no flick), text words
 * (into the field that has the cursor), key code, back, wait ms, volume n (the phone's media volume; HyperOS ignores the shell's).
 *
 * A provider, as Android makes those before anything else of the app.
 */
class DebugHooks : ContentProvider() {
    @Volatile private var front: Activity? = null
    private val touches = Executors.newSingleThreadExecutor()

    override fun onCreate(): Boolean {
        val app = context!!.applicationContext as Application
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { front = a }
            override fun onActivityPaused(a: Activity) { if (front === a) front = null }
            override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                intent.getStringExtra("do")?.let { script -> touches.execute { run(script) } }
                if (intent.extras?.keySet().orEmpty().any { it != "do" }) (front as? CameraActivity)?.handleCommands(intent)
                    ?: Log.w(TAG, "hooks: the camera isn't in front (${front?.javaClass?.simpleName})")
            }
        }
        val filter = IntentFilter(ACTION)
        // From adb only: its shell holds this permission, apps from a store can't (any of them could have pressed Record here).
        val from = android.Manifest.permission.DUMP
        if (android.os.Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, from, null, Context.RECEIVER_EXPORTED)
        else app.registerReceiver(receiver, filter, from, null)
        return true
    }

    private fun run(script: String) = script.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
        val word = line.substringBefore(' ')
        val rest = line.substringAfter(' ', "")
        val n = rest.split(' ').mapNotNull { it.toFloatOrNull() }
        runCatching {
            when (word) {
                "tap" -> stroke(n[0], n[1], n[0], n[1], 60, ease = false)
                "hold" -> stroke(n[0], n[1], n[0], n[1], n[2].toLong(), ease = false)
                "swipe" -> stroke(n[0], n[1], n[2], n[3], n[4].toLong(), ease = false)
                "drag" -> stroke(n[0], n[1], n[2], n[3], n[4].toLong(), ease = true)
                "text" -> onScreen { (it.findFocus() as EditText).run { text.replace(selectionStart, selectionEnd, rest) } }
                "key" -> press(n[0].roundToInt())
                "back" -> press(KeyEvent.KEYCODE_BACK)
                "volume" -> context!!.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, n[0].roundToInt(), 0)
                "wait" -> SystemClock.sleep(n[0].toLong())
                else -> error("no such thing")
            }
        }.onFailure { Log.w(TAG, "hooks: \"$line\": $it") }
    }

    private fun stroke(x0: Float, y0: Float, x1: Float, y1: Float, ms: Long, ease: Boolean) {
        val down = SystemClock.uptimeMillis()
        val window = onMain { windowAt(x0, y0) } ?: error("none of the app's windows is there")
        fun send(action: Int, x: Float, y: Float) = onMain {
            val at = IntArray(2).also { window.getLocationOnScreen(it) }
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x - at[0], y - at[1], 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            window.dispatchTouchEvent(e)
            e.recycle()
        }
        send(MotionEvent.ACTION_DOWN, x0, y0)
        while (true) {
            val t = ((SystemClock.uptimeMillis() - down) / ms.toFloat()).coerceAtMost(1f)
            val f = if (ease) 1 - (1 - t) * (1 - t) else t
            if (x0 != x1 || y0 != y1) send(MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f)
            if (t >= 1f) break
            SystemClock.sleep(8)
        }
        send(MotionEvent.ACTION_UP, x1, y1)
    }

    /** The app's window that a touch there goes to: the topmost one there, or a dialog above it, which takes those beside it too. */
    private fun windowAt(x: Float, y: Float): View? = windows().firstOrNull { v ->
        val at = IntArray(2).also { v.getLocationOnScreen(it) }
        val flags = (v.layoutParams as WindowManager.LayoutParams).flags
        flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0 &&
            (x >= at[0] && y >= at[1] && x < at[0] + v.width && y < at[1] + v.height ||
                flags and (WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0)
    }
    /** The app's windows on the screen, the topmost first. */
    private fun windows() = WindowInspector.getGlobalWindowViews().filter { it.isShown && it.windowVisibility == View.VISIBLE }.asReversed()

    private fun press(code: Int) = onScreen { v ->
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) v.dispatchKeyEvent(KeyEvent(action, code))
    }
    /** With the window that has the keys. */
    private fun onScreen(what: (View) -> Unit) = onMain { what(windows().first { it.hasWindowFocus() }) }

    /** On the main thread, and back once it's done, as real input waits for the app. */
    private fun <T> onMain(what: () -> T): T {
        val task = FutureTask(what)
        main.post(task)
        return task.get(5, TimeUnit.SECONDS)
    }
    private val main = Handler(Looper.getMainLooper())

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(u: Uri) = null
    override fun insert(u: Uri, v: ContentValues?) = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    private companion object {
        const val ACTION = "com.authrec.DEBUG"
        const val TAG = "AuthRec"
    }
}
