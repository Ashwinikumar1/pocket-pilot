package dev.mobilecontrol.agent.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.TargetApi
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Every physical action the agent can take. All methods block until the action is
 * done (or failed) and must be called from a worker thread, never the main thread.
 */
class DeviceActions(
    private val service: PhoneControlService,
    private val screen: ScreenReader,
) {
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    // ---------- Tapping ----------

    fun tapElement(index: Int, longPress: Boolean): String {
        val el = screen.element(index)
        val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK

        // Prefer a semantic click on the node (or its nearest clickable ancestor):
        // it works even if the element is partly covered and is independent of layout.
        var n: AccessibilityNodeInfo? = el.node
        var hops = 0
        while (n != null && hops < 8) {
            val canDo = if (longPress) n.isLongClickable else n.isClickable
            if (canDo && n.isEnabled) {
                if (n.performAction(action)) return "${verb(longPress)} [$index]"
                break
            }
            n = n.parent
            hops++
        }
        // Fallback: a real touch at the element's centre.
        val x = el.bounds.centerX()
        val y = el.bounds.centerY()
        if (gestureTap(x, y, longPress)) return "${verb(longPress)} [$index] with a touch at ($x,$y)"
        throw ToolError("Could not tap [$index]. It may be disabled or covered — call get_screen.")
    }

    fun tap(x: Int, y: Int, longPress: Boolean): String {
        checkPoint(x, y)
        if (!gestureTap(x, y, longPress)) throw ToolError("The touch at ($x,$y) was cancelled by the system.")
        return "${verb(longPress)} at ($x,$y)"
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String {
        checkPoint(x1, y1)
        checkPoint(x2, y2)
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        if (!dispatch(path, durationMs)) throw ToolError("The swipe was cancelled by the system.")
        return "Swiped ($x1,$y1) → ($x2,$y2)"
    }

    private fun gestureTap(x: Int, y: Int, longPress: Boolean): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return dispatch(path, if (longPress) 700L else 60L)
    }

    private fun dispatch(path: Path, durationMs: Long): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val done = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val accepted = service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                completed.set(true)
                done.countDown()
            }

            override fun onCancelled(g: GestureDescription?) {
                done.countDown()
            }
        }, null)
        if (!accepted) return false
        done.await(durationMs + 3_000, TimeUnit.MILLISECONDS)
        return completed.get()
    }

    // ---------- Typing ----------

    fun typeText(text: String, index: Int?, append: Boolean, submit: Boolean): String {
        val target: AccessibilityNodeInfo = if (index != null) {
            val node = findEditable(screen.element(index).node)
                ?: throw ToolError("Element [$index] is not a text field.")
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node
        } else {
            screen.root()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                ?: throw ToolError("No text field is focused. Pass the index of the input field.")
        }

        val showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && target.isShowingHintText
        val existing = if (append && !showingHint) target.text?.toString().orEmpty() else ""
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
        }
        if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            throw ToolError("The field refused the text. Try tapping it first, then type_text again.")
        }
        if (submit) pressEnter(target)
        return "Typed ${text.length} characters" + if (submit) " and pressed Enter" else ""
    }

    private fun findEditable(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (start.isEditable) return start
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(start) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 200) {
            val n = queue.removeFirst()
            visited++
            if (n.isEditable) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    private fun pressEnter(target: AccessibilityNodeInfo?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw ToolError("Enter key needs Android 11+. Tap the on-screen send/search button instead.")
        }
        val node = target ?: screen.root()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: throw ToolError("No focused text field to press Enter in.")
        if (!node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) {
            throw ToolError("This field does not accept Enter. Tap the on-screen send/search button.")
        }
    }

    // ---------- Keys & scrolling ----------

    fun pressKey(key: String): String {
        if (key == "enter") {
            pressEnter(null)
            return "Pressed Enter"
        }
        val action = when (key) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            "lock_screen" -> requireApi(Build.VERSION_CODES.P, key) { AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN }
            else -> throw ToolError("Unknown key '$key'.")
        }
        if (!service.performGlobalAction(action)) throw ToolError("The system rejected '$key'.")
        return "Pressed $key"
    }

    fun scroll(direction: String, index: Int?): String {
        val node: AccessibilityNodeInfo? = if (index != null) {
            var n: AccessibilityNodeInfo? = screen.element(index).node
            while (n != null && !n.isScrollable) n = n.parent
            n ?: throw ToolError("Element [$index] is not inside anything scrollable.")
        } else {
            screen.largestScrollable()
        }

        if (node != null) {
            val directional = when (direction) {
                "up" -> AccessibilityAction.ACTION_SCROLL_UP
                "down" -> AccessibilityAction.ACTION_SCROLL_DOWN
                "left" -> AccessibilityAction.ACTION_SCROLL_LEFT
                else -> AccessibilityAction.ACTION_SCROLL_RIGHT
            }
            val generic = if (direction == "down" || direction == "right") {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (node.performAction(directional.id) || node.performAction(generic)) {
                return "Scrolled $direction. Call get_screen to see the new content."
            }
        }

        // Fallback: swipe across the middle of the screen (content moves opposite to the finger).
        val (w, h) = screenSize(service)
        val cx = w / 2
        val cy = h / 2
        when (direction) {
            "down" -> swipe(cx, (h * 0.75).toInt(), cx, (h * 0.30).toInt(), 350)
            "up" -> swipe(cx, (h * 0.30).toInt(), cx, (h * 0.75).toInt(), 350)
            "right" -> swipe((w * 0.85).toInt(), cy, (w * 0.15).toInt(), cy, 350)
            else -> swipe((w * 0.15).toInt(), cy, (w * 0.85).toInt(), cy, 350)
        }
        return "Scrolled $direction with a swipe. Call get_screen to see the new content."
    }

    // ---------- Apps & links ----------

    private data class App(val label: String, val pkg: String)

    private fun launchableApps(): List<App> {
        val pm = service.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
    }

    fun listApps(query: String?): String {
        val q = query?.trim()?.lowercase().orEmpty()
        val apps = launchableApps().filter {
            q.isEmpty() || it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q)
        }
        if (apps.isEmpty()) return "No installed apps match '$query'."
        return apps.joinToString("\n") { "${it.label} — ${it.pkg}" }
    }

    fun openApp(nameOrPackage: String): String {
        val pm = service.packageManager
        val wanted = nameOrPackage.trim()
        val apps = launchableApps()
        val app = apps.firstOrNull { it.pkg == wanted }
            ?: apps.firstOrNull { it.label.equals(wanted, ignoreCase = true) }
            ?: apps.filter { it.label.contains(wanted, ignoreCase = true) }.let { matches ->
                when (matches.size) {
                    0 -> throw ToolError("No app called '$wanted'. Use list_apps to see what is installed.")
                    1 -> matches[0]
                    else -> throw ToolError(
                        "'$wanted' matches several apps: " +
                            matches.take(8).joinToString { "${it.label} (${it.pkg})" } +
                            ". Call open_app with the exact package name."
                    )
                }
            }
        val launch = pm.getLaunchIntentForPackage(app.pkg)
            ?: throw ToolError("${app.label} cannot be launched.")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        service.startActivity(launch)
        return "Opened ${app.label} (${app.pkg}). Call get_screen once it has loaded."
    }

    fun openUrl(url: String): String {
        val uri = Uri.parse(url.trim())
        val scheme = uri.scheme?.lowercase()
        if (scheme !in ALLOWED_URL_SCHEMES) {
            throw ToolError("Only these link types are allowed: ${ALLOWED_URL_SCHEMES.joinToString()}.")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            service.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ToolError("No app on this phone can open $scheme links.")
        }
        return "Opened $scheme link. Call get_screen to see the result."
    }

    // ---------- Screenshot ----------

    /** Returns a JPEG, scaled so its longest side is at most [maxSide] pixels. */
    @TargetApi(Build.VERSION_CODES.R)
    fun screenshotJpeg(maxSide: Int = 1280): ByteArray {
        val done = CountDownLatch(1)
        val result = AtomicReference<AccessibilityService.ScreenshotResult?>()
        val error = AtomicReference<Int?>()
        service.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            screenshotExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    result.set(r)
                    done.countDown()
                }

                override fun onFailure(errorCode: Int) {
                    error.set(errorCode)
                    done.countDown()
                }
            },
        )
        if (!done.await(5, TimeUnit.SECONDS)) throw ToolError("Screenshot timed out.")
        val shot = result.get() ?: throw ToolError(
            if (error.get() == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                "Screenshots are rate-limited by Android. Wait a moment and retry."
            } else {
                "Screenshot failed (code ${error.get()}). Secure apps block screenshots."
            }
        )

        val buffer = shot.hardwareBuffer
        val bitmap = try {
            Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)
                ?.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw ToolError("Could not decode the screenshot.")
        } finally {
            buffer.close()
        }
        val scale = minOf(1f, maxSide.toFloat() / maxOf(bitmap.width, bitmap.height))
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
        } else {
            bitmap
        }
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
            out.toByteArray()
        }
    }

    // ---------- Helpers ----------

    /**
     * Android hides permission dialogs and similar screens from accessibility services so
     * automation can't grant permissions behind the user's back. Blind coordinate gestures
     * would still land on them, so we refuse: these choices stay with the user.
     */
    private fun refuseIfProtectedScreen() {
        if (screen.isProtectedScreenShowing()) {
            throw ToolError(
                "A protected system screen (such as a permission dialog) is showing. " +
                    "Do not tap it. Ask the user to choose on the phone, then call get_screen."
            )
        }
    }

    private fun checkPoint(x: Int, y: Int) {
        refuseIfProtectedScreen()
        val (w, h) = screenSize(service)
        if (x !in 0 until w || y !in 0 until h) {
            throw ToolError("Point ($x,$y) is off screen. The screen is ${w}x$h.")
        }
    }

    private fun verb(longPress: Boolean) = if (longPress) "Long-pressed" else "Tapped"

    private inline fun requireApi(api: Int, key: String, value: () -> Int): Int {
        if (Build.VERSION.SDK_INT < api) throw ToolError("'$key' is not supported on this Android version.")
        return value()
    }

    companion object {
        private val ALLOWED_URL_SCHEMES = setOf("https", "http", "tel", "sms", "smsto", "mailto", "geo", "market")

        /** Full physical screen size in pixels (the coordinate space gestures use). */
        fun screenSize(context: Context): Pair<Int, Int> {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val m = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(m)
                m.widthPixels to m.heightPixels
            }
        }
    }
}
