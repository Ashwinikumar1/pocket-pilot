package dev.mobilecontrol.agent.mcp

import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Minimal MCP server core: JSON-RPC 2.0 in, JSON-RPC 2.0 out. It knows nothing about
 * HTTP or sockets, so any transport can reuse it:
 *   - now:   [LocalMcpServer] (Streamable HTTP, POST /mcp on 127.0.0.1)
 *   - later: the outbound WebSocket to the ADK agent on Cloud Run
 *
 * Supports: initialize, ping, tools/list, tools/call, notifications/\*.
 */
class McpProtocol(private val tools: ToolRegistry) {

    /** Returns the JSON response text, or null when nothing needs to be sent back (notifications only). */
    fun handle(body: String): String? {
        val parsed = try {
            JSONTokener(body).nextValue()
        } catch (e: JSONException) {
            return error(null, PARSE_ERROR, "Parse error").toString()
        }
        return when (parsed) {
            is JSONObject -> handleMessage(parsed)?.toString()
            is JSONArray -> { // batch (protocol 2025-03-26)
                if (parsed.length() == 0) return error(null, INVALID_REQUEST, "Empty batch").toString()
                val out = JSONArray()
                for (i in 0 until minOf(parsed.length(), MAX_BATCH)) {
                    val msg = parsed.optJSONObject(i)
                    val r = if (msg == null) error(null, INVALID_REQUEST, "Invalid request") else handleMessage(msg)
                    r?.let { out.put(it) }
                }
                if (out.length() == 0) null else out.toString()
            }
            else -> error(null, INVALID_REQUEST, "Invalid request").toString()
        }
    }

    private fun handleMessage(msg: JSONObject): JSONObject? {
        if (msg.optString("jsonrpc") != "2.0") return error(msg.opt("id"), INVALID_REQUEST, "jsonrpc must be 2.0")
        val method = msg.optString("method", "")
        val hasId = msg.has("id") && !msg.isNull("id")
        val id = msg.opt("id")

        // Responses from the client (we never send requests yet) and notifications get no reply.
        if (method.isEmpty()) return null
        if (!hasId) {
            if (!method.startsWith("notifications/")) Log.d(TAG, "Ignoring notification $method")
            return null
        }

        val params = msg.optJSONObject("params") ?: JSONObject()
        return try {
            when (method) {
                "initialize" -> result(id, initialize(params))
                "ping" -> result(id, JSONObject())
                "tools/list" -> result(id, JSONObject().put("tools", tools.listJson()))
                "tools/call" -> callTool(id, params)
                else -> error(id, METHOD_NOT_FOUND, "Method not found: $method")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Internal error handling $method", e)
            error(id, INTERNAL_ERROR, "Internal error")
        }
    }

    private fun initialize(params: JSONObject): JSONObject {
        val requested = params.optString("protocolVersion")
        val version = if (requested in SUPPORTED_VERSIONS) requested else SUPPORTED_VERSIONS.first()
        return JSONObject()
            .put("protocolVersion", version)
            .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
            .put("serverInfo", JSONObject().put("name", "android-phone").put("version", "0.1.0"))
            .put(
                "instructions",
                "Controls an Android phone. Loop: get_screen → act (prefer tap_element) → get_screen to verify. " +
                    "Ask the user before sending messages, calling, paying, purchasing or deleting anything."
            )
    }

    private fun callTool(id: Any?, params: JSONObject): JSONObject {
        val name = params.optString("name")
        if (!tools.has(name)) return error(id, INVALID_PARAMS, "Unknown tool: $name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        return result(id, tools.call(name, args).toJson())
    }

    private fun result(id: Any?, result: JSONObject) =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

    private fun error(id: Any?, code: Int, message: String) =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))

    companion object {
        private const val TAG = "McpProtocol"
        private const val MAX_BATCH = 20

        /** Newest first; we echo the client's version when we support it. */
        val SUPPORTED_VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")

        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val INTERNAL_ERROR = -32603
    }
}
