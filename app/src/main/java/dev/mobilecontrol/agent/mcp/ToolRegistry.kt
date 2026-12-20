package dev.mobilecontrol.agent.mcp

import android.os.Build
import android.util.Base64
import android.util.Log
import dev.mobilecontrol.agent.control.PhoneControlService
import dev.mobilecontrol.agent.control.ToolError
import org.json.JSONArray
import org.json.JSONObject

/** Result of a tool call, already in MCP `CallToolResult` shape. */
class ToolResult(val content: JSONArray, val isError: Boolean = false) {
    fun toJson(): JSONObject = JSONObject().put("content", content).put("isError", isError)

    companion object {
        fun text(s: String, isError: Boolean = false) =
            ToolResult(JSONArray().put(JSONObject().put("type", "text").put("text", s)), isError)

        fun image(jpeg: ByteArray, caption: String) = ToolResult(
            JSONArray()
                .put(
                    JSONObject().put("type", "image")
                        .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                        .put("mimeType", "image/jpeg")
                )
                .put(JSONObject().put("type", "text").put("text", caption))
        )
    }
}

/**
 * The MCP tool surface: names, descriptions and JSON schemas the model sees, plus
 * validated dispatch to [dev.mobilecontrol.agent.control.DeviceActions].
 *
 * Transport-agnostic — the same registry serves the local HTTP server now and the
 * outbound WebSocket to Cloud Run later.
 */
class ToolRegistry(private val service: PhoneControlService) {

    private class Tool(
        val name: String,
        val description: String,
        val properties: JSONObject,
        val required: List<String> = emptyList(),
        val readOnly: Boolean = false,
        val run: (JSONObject) -> ToolResult,
    )

    /** One UI action at a time — concurrent taps/typing would interleave unpredictably. */
    private val actionLock = Any()

    private val tools: List<Tool> = buildList {
        add(Tool(
            name = "get_screen",
            description = "Read what is on screen now. Returns the foreground app and a numbered list of " +
                "elements (type, text, id, state, centre point). Call this before acting and after every " +
                "action to check the result. Indexes change on every call.",
            properties = props(intProp("max_elements", "Maximum elements to list (20-300, default 150).")),
            readOnly = true,
        ) { a ->
            val max = optInt(a, "max_elements", 150, 20, 300)
            ToolResult.text(service.screen.snapshot(max))
        })

        add(Tool(
            name = "tap_element",
            description = "Tap an element by its [index] from the latest get_screen. Preferred over tap(x,y).",
            properties = props(
                intProp("index", "Element index from get_screen."),
                boolProp("long_press", "Long-press instead of tap (default false)."),
            ),
            required = listOf("index"),
        ) { a ->
            ToolResult.text(service.actions.tapElement(reqInt(a, "index", 1, 10_000), a.optBoolean("long_press", false)))
        })

        add(Tool(
            name = "tap",
            description = "Tap at a point. Use only when the target is not in get_screen (games, maps, canvas " +
                "views, or something seen in a screenshot). With normalized=true, x and y are 0-1000 across " +
                "the screen width and height (use this for points read from a screenshot).",
            properties = props(
                intProp("x", "X: pixels from the left, or 0-1000 if normalized."),
                intProp("y", "Y: pixels from the top, or 0-1000 if normalized."),
                boolProp("normalized", "true = x and y are 0-1000 fractions of the screen (default false)."),
                boolProp("long_press", "Long-press instead of tap (default false)."),
            ),
            required = listOf("x", "y"),
        ) { a ->
            val longPress = a.optBoolean("long_press", false)
            if (a.optBoolean("normalized", false)) {
                val (w, h) = dev.mobilecontrol.agent.control.DeviceActions.screenSize(service)
                val nx = reqInt(a, "x", 0, 1000)
                val ny = reqInt(a, "y", 0, 1000)
                ToolResult.text(service.actions.tap(minOf(w - 1, nx * w / 1000), minOf(h - 1, ny * h / 1000), longPress))
            } else {
                ToolResult.text(service.actions.tap(reqInt(a, "x", 0, 20_000), reqInt(a, "y", 0, 20_000), longPress))
            }
        })

        add(Tool(
            name = "swipe",
            description = "Swipe from (x1,y1) to (x2,y2) in pixels. For lists prefer scroll.",
            properties = props(
                intProp("x1", "Start X."), intProp("y1", "Start Y."),
                intProp("x2", "End X."), intProp("y2", "End Y."),
                intProp("duration_ms", "Swipe duration 50-3000 ms (default 300)."),
            ),
            required = listOf("x1", "y1", "x2", "y2"),
        ) { a ->
            ToolResult.text(service.actions.swipe(
                reqInt(a, "x1", 0, 20_000), reqInt(a, "y1", 0, 20_000),
                reqInt(a, "x2", 0, 20_000), reqInt(a, "y2", 0, 20_000),
                optInt(a, "duration_ms", 300, 50, 3_000).toLong(),
            ))
        })

        add(Tool(
            name = "scroll",
            description = "Scroll to reveal more content. 'down' shows content further down. Scrolls the given " +
                "element's container, or the main scrollable area if no index is given.",
            properties = props(
                enumProp("direction", "Direction to move the content view.", listOf("up", "down", "left", "right")),
                intProp("index", "Optional element index inside the list to scroll."),
            ),
            required = listOf("direction"),
        ) { a ->
            val dir = reqEnum(a, "direction", setOf("up", "down", "left", "right"))
            ToolResult.text(service.actions.scroll(dir, optIndex(a)))
        })

        add(Tool(
            name = "type_text",
            description = "Type text into a text field. Pass the field's index, or omit it to use the focused field. " +
                "Replaces existing text unless append=true. submit=true presses Enter/Search/Send afterwards.",
            properties = props(
                strProp("text", "Text to type (max 5000 characters)."),
                intProp("index", "Optional index of the text field."),
                boolProp("append", "Add to existing text instead of replacing (default false)."),
                boolProp("submit", "Press Enter after typing (default false)."),
            ),
            required = listOf("text"),
        ) { a ->
            val text = reqString(a, "text", 5_000)
            ToolResult.text(service.actions.typeText(text, optIndex(a), a.optBoolean("append", false), a.optBoolean("submit", false)))
        })

        add(Tool(
            name = "press_key",
            description = "Press a system key.",
            properties = props(enumProp("key", "Key to press.", KEYS)),
            required = listOf("key"),
        ) { a -> ToolResult.text(service.actions.pressKey(reqEnum(a, "key", KEYS.toSet()))) })

        add(Tool(
            name = "open_app",
            description = "Open an installed app by name (e.g. 'WhatsApp') or package (e.g. 'com.whatsapp').",
            properties = props(strProp("name", "App name or package name.")),
            required = listOf("name"),
        ) { a -> ToolResult.text(service.actions.openApp(reqString(a, "name", 200))) })

        add(Tool(
            name = "list_apps",
            description = "List installed apps that can be opened, as 'Label — package'. Optional filter.",
            properties = props(strProp("query", "Optional text to filter by name or package.")),
            readOnly = true,
        ) { a -> ToolResult.text(service.actions.listApps(a.optString("query").take(200).ifBlank { null })) })

        add(Tool(
            name = "open_url",
            description = "Open a link: https/http web page, tel: (opens dialer, does not call), sms:/smsto:, " +
                "mailto:, geo: (maps) or market: (Play Store).",
            properties = props(strProp("url", "The URL to open.")),
            required = listOf("url"),
        ) { a -> ToolResult.text(service.actions.openUrl(reqString(a, "url", 2_000))) })

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            add(Tool(
                name = "take_screenshot",
                description = "Capture the screen as an image. Use when get_screen does not show what you need " +
                    "(images, games, custom-drawn UI). Costs more than get_screen.",
                properties = props(),
                readOnly = true,
            ) { _ ->
                val jpeg = service.actions.screenshotJpeg()
                ToolResult.image(jpeg, "Screenshot of ${service.screen.currentPackage() ?: "current screen"}. " +
                    "To tap something in it, use tap with normalized=true (0-1000 across the image).")
            })
        }

        add(Tool(
            name = "wait",
            description = "Wait for the UI to settle (e.g. after opening an app or while something loads).",
            properties = props(intProp("ms", "Milliseconds to wait, 100-5000 (default 1000).")),
            readOnly = true,
        ) { a ->
            val ms = optInt(a, "ms", 1_000, 100, 5_000)
            Thread.sleep(ms.toLong())
            ToolResult.text("Waited $ms ms")
        })
    }

    private val byName = tools.associateBy { it.name }

    fun has(name: String) = name in byName

    fun listJson(): JSONArray = JSONArray().apply {
        tools.forEach { t ->
            put(
                JSONObject()
                    .put("name", t.name)
                    .put("description", t.description)
                    .put(
                        "inputSchema",
                        JSONObject()
                            .put("type", "object")
                            .put("properties", t.properties)
                            .put("required", JSONArray(t.required))
                    )
                    .put("annotations", JSONObject().put("readOnlyHint", t.readOnly))
            )
        }
    }

    /** Runs a tool. Agent-fixable problems come back as `isError` results, never exceptions. */
    fun call(name: String, args: JSONObject): ToolResult {
        val tool = byName[name] ?: throw IllegalArgumentException("Unknown tool: $name")
        if (PhoneControlService.instance !== service) {
            return ToolResult.text("Phone control is turned off. Enable it in Settings → Accessibility.", true)
        }
        return try {
            if (tool.readOnly) tool.run(args) else synchronized(actionLock) { tool.run(args) }
        } catch (e: ToolError) {
            ToolResult.text(e.message ?: "Tool failed", isError = true)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            ToolResult.text("Interrupted", isError = true)
        } catch (e: Exception) {
            Log.e(TAG, "Tool $name crashed", e)
            ToolResult.text("$name failed unexpectedly (${e.javaClass.simpleName}). Call get_screen and try another way.", true)
        }
    }

    // ---------- schema + validation helpers ----------

    private fun props(vararg p: Pair<String, JSONObject>) = JSONObject().apply { p.forEach { put(it.first, it.second) } }
    private fun intProp(n: String, d: String) = n to JSONObject().put("type", "integer").put("description", d)
    private fun boolProp(n: String, d: String) = n to JSONObject().put("type", "boolean").put("description", d)
    private fun strProp(n: String, d: String) = n to JSONObject().put("type", "string").put("description", d)
    private fun enumProp(n: String, d: String, values: List<String>) =
        n to JSONObject().put("type", "string").put("description", d).put("enum", JSONArray(values))

    private fun reqInt(a: JSONObject, key: String, min: Int, max: Int): Int {
        if (!a.has(key)) throw ToolError("Missing required argument '$key'.")
        val v = a.opt(key)
        val n = (v as? Number)?.toInt() ?: (v as? String)?.toIntOrNull()
            ?: throw ToolError("'$key' must be an integer.")
        if (n < min || n > max) throw ToolError("'$key' must be between $min and $max.")
        return n
    }

    private fun optInt(a: JSONObject, key: String, default: Int, min: Int, max: Int): Int =
        if (!a.has(key) || a.isNull(key)) default else reqInt(a, key, min, max)

    private fun optIndex(a: JSONObject): Int? =
        if (!a.has("index") || a.isNull("index")) null else reqInt(a, "index", 1, 10_000)

    private fun reqString(a: JSONObject, key: String, maxLen: Int): String {
        val v = a.opt(key) as? String ?: throw ToolError("Missing required string '$key'.")
        if (v.isEmpty()) throw ToolError("'$key' must not be empty.")
        if (v.length > maxLen) throw ToolError("'$key' is too long (max $maxLen characters).")
        return v
    }

    private fun reqEnum(a: JSONObject, key: String, allowed: Set<String>): String {
        val v = reqString(a, key, 40).lowercase()
        if (v !in allowed) throw ToolError("'$key' must be one of: ${allowed.joinToString()}.")
        return v
    }

    companion object {
        private const val TAG = "ToolRegistry"
        private val KEYS = listOf("back", "home", "recents", "notifications", "quick_settings", "power_dialog", "lock_screen", "enter")
    }
}
