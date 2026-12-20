package dev.mobilecontrol.agent.control

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Thrown for problems the agent can fix (bad index, nothing focused, ...). Message is sent to the agent. */
class ToolError(message: String) : Exception(message)

data class UiElement(val index: Int, val node: AccessibilityNodeInfo, val bounds: Rect)

/**
 * Turns the accessibility node tree into a short, indexed list the model can reason about:
 *
 *   App: com.whatsapp | Screen 1080x2400 | Keyboard: hidden
 *   [1] EditText hint="Search" id=search_src_text (editable) @540,210
 *   [2] LinearLayout "Mom · Running late" (clickable) @540,480
 *
 * The indexes are remembered so `tap_element(2)` can act on the exact node.
 */
class ScreenReader(private val service: PhoneControlService) {

    private val lock = Any()
    private var cache: List<UiElement> = emptyList()

    fun root(): AccessibilityNodeInfo? =
        service.rootInActiveWindow
            ?: service.windows.firstOrNull { it.isActive }?.root

    fun currentPackage(): String? =
        root()?.packageName?.toString() ?: service.lastWindowPackage

    fun snapshot(maxElements: Int): String {
        val root = root() ?: return unreadableScreenMessage()

        val elements = ArrayList<UiElement>()
        val lines = ArrayList<String>()
        var truncated = false

        fun visit(node: AccessibilityNodeInfo, depth: Int, labelledByAncestor: Boolean) {
            if (depth > MAX_DEPTH || !node.isVisibleToUser) return
            val actionable = isActionable(node)
            var childrenLabelled = labelledByAncestor

            // Plain text already folded into a clickable parent's label is noise — skip it.
            val skip = labelledByAncestor && !actionable
            if (!skip && (actionable || hasOwnLabel(node))) {
                if (elements.size >= maxElements) {
                    truncated = true
                    return
                }
                val bounds = Rect().also { node.getBoundsInScreen(it) }
                if (!bounds.isEmpty) {
                    val index = elements.size + 1
                    val usedDescendantText = isTappable(node) && ownLabel(node) == null
                    elements += UiElement(index, node, bounds)
                    lines += describe(index, node, bounds)
                    if (usedDescendantText) childrenLabelled = true
                }
            }
            for (i in 0 until node.childCount) {
                if (truncated) return
                node.getChild(i)?.let { visit(it, depth + 1, childrenLabelled) }
            }
        }
        visit(root, 0, false)

        synchronized(lock) { cache = elements }

        val (w, h) = DeviceActions.screenSize(service)
        val keyboard = if (isKeyboardOpen()) "open" else "hidden"
        return buildString {
            append("App: ${root.packageName ?: "unknown"} | Screen ${w}x$h | Keyboard: $keyboard\n")
            if (lines.isEmpty()) append("(no readable elements — try take_screenshot)\n")
            lines.forEach { append(it).append('\n') }
            if (truncated) append("(list truncated at $maxElements elements — scroll or raise max_elements)\n")
        }.trimEnd()
    }

    /** Looks up an element from the latest snapshot, failing clearly if it is gone. */
    fun element(index: Int): UiElement {
        val el = synchronized(lock) { cache.getOrNull(index - 1) }
            ?: throw ToolError("No element [$index]. Call get_screen to get fresh indexes.")
        if (!el.node.refresh()) {
            throw ToolError("Element [$index] is no longer on screen. Call get_screen again.")
        }
        return el
    }

    /** Biggest visible scrollable container, used when the agent doesn't name one. */
    fun largestScrollable(): AccessibilityNodeInfo? {
        val root = root() ?: return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > MAX_DEPTH || !node.isVisibleToUser) return
            if (node.isScrollable) {
                val r = Rect().also { node.getBoundsInScreen(it) }
                val area = r.width() * r.height()
                if (area > bestArea) {
                    best = node
                    bestArea = area
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, depth + 1) }
        }
        visit(root, 0)
        return best
    }

    /** True when the focused window is one Android hides from us (e.g. a permission dialog). */
    fun isProtectedScreenShowing(): Boolean {
        val w = service.windows.firstOrNull { it.isFocused } ?: return false
        return w.root == null
    }

    /**
     * Android 14+ hides "data sensitive" windows (permission dialogs, some system screens)
     * from accessibility services that are not genuine disability tools: they cannot read
     * OR tap them. That protects users from agents auto-granting permissions, so we never
     * try to work around it. Instead we tell the agent to hand this step to the user.
     */
    private fun unreadableScreenMessage(): String {
        val windows = service.windows
        val focused = windows.firstOrNull { it.isFocused } ?: windows.firstOrNull { it.isActive }
        val hidden = focused != null && focused.root == null
        val title = focused?.title?.toString()?.takeIf { it.isNotBlank() }
        return if (hidden || windows.isEmpty()) {
            "PROTECTED SCREEN: Android is showing a protected system screen" +
                (title?.let { " (\"${clip(it)}\")" } ?: "") +
                ", such as a permission dialog. Assistants cannot read or tap it, by design. " +
                "Ask the user to make this choice on the phone themselves, then call get_screen."
        } else {
            "Screen not readable (no active window). It may be the lock screen, a secure app, " +
                "or the phone is busy. Try wait then get_screen again."
        }
    }

    private fun isKeyboardOpen(): Boolean =
        service.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    private fun isActionable(n: AccessibilityNodeInfo) =
        n.isClickable || n.isLongClickable || n.isEditable || n.isScrollable || n.isCheckable

    private fun isTappable(n: AccessibilityNodeInfo) = n.isClickable || n.isLongClickable

    private fun hasOwnLabel(n: AccessibilityNodeInfo) = ownLabel(n) != null

    private fun ownLabel(n: AccessibilityNodeInfo): String? {
        if (n.isPassword) return null
        val text = if (showingHint(n)) null else n.text?.toString()
        return text?.takeIf { it.isNotBlank() }
            ?: n.contentDescription?.toString()?.takeIf { it.isNotBlank() }
    }

    private fun descendantText(n: AccessibilityNodeInfo): String? {
        val parts = ArrayList<String>()
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (parts.size >= 3 || depth > 6) return
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                if (!c.isVisibleToUser) continue
                ownLabel(c)?.let { parts += it }
                visit(c, depth + 1)
                if (parts.size >= 3) return
            }
        }
        visit(n, 0)
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun showingHint(n: AccessibilityNodeInfo) =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && n.isShowingHintText

    private fun describe(index: Int, n: AccessibilityNodeInfo, r: Rect): String {
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "View"
        val sb = StringBuilder("[$index] $cls")

        when {
            n.isPassword -> sb.append(" \"(password field)\"")
            else -> {
                // Only tappable rows borrow their children's text. Scroll containers would
                // otherwise swallow the whole screen into one misleading label.
                val label = ownLabel(n) ?: if (isTappable(n)) descendantText(n) else null
                label?.let { sb.append(" \"").append(clip(it)).append('"') }
            }
        }
        if (n.isEditable) {
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) n.hintText else null
            val hintText = hint?.toString() ?: if (showingHint(n)) n.text?.toString() else null
            hintText?.takeIf { it.isNotBlank() }?.let { sb.append(" hint=\"").append(clip(it)).append('"') }
        }
        n.viewIdResourceName?.substringAfter(":id/")?.let { sb.append(" id=").append(it) }

        val flags = buildList {
            if (n.isClickable) add("clickable")
            if (n.isLongClickable) add("long-clickable")
            if (n.isEditable) add("editable")
            if (n.isScrollable) add("scrollable")
            if (n.isCheckable) add(if (n.isChecked) "checked" else "unchecked")
            if (n.isSelected) add("selected")
            if (n.isFocused) add("focused")
            if (!n.isEnabled) add("disabled")
        }
        if (flags.isNotEmpty()) sb.append(" (").append(flags.joinToString(", ")).append(')')
        sb.append(" @").append(r.centerX()).append(',').append(r.centerY())
        return sb.toString()
    }

    private fun clip(s: String): String {
        val oneLine = s.replace('\n', ' ').replace('"', '\'').trim()
        return if (oneLine.length <= MAX_LABEL) oneLine else oneLine.take(MAX_LABEL - 1) + "…"
    }

    companion object {
        private const val MAX_DEPTH = 60
        private const val MAX_LABEL = 80
    }
}
