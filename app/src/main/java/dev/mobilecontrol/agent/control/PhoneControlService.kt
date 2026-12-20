package dev.mobilecontrol.agent.control

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import dev.mobilecontrol.agent.AppSettings
import dev.mobilecontrol.agent.mcp.LocalMcpServer
import dev.mobilecontrol.agent.mcp.McpProtocol
import dev.mobilecontrol.agent.mcp.ToolRegistry

/**
 * The piece that actually controls the phone. Android binds this service once the
 * user enables "Pocket Pilot control" in Settings → Accessibility. It also hosts the
 * dev-mode MCP server, so the server lives exactly as long as control is possible
 * (no separate foreground service needed).
 */
class PhoneControlService : AccessibilityService() {

    lateinit var screen: ScreenReader
        private set
    lateinit var actions: DeviceActions
        private set

    @Volatile
    var lastWindowPackage: String? = null
        private set

    private var server: LocalMcpServer? = null

    @Volatile
    var serverError: String? = null
        private set

    val isServerRunning: Boolean get() = server?.isRunning == true

    override fun onServiceConnected() {
        super.onServiceConnected()
        screen = ScreenReader(this)
        actions = DeviceActions(this, screen)
        instance = this
        Log.i(TAG, "Accessibility control connected")
        applyServerSetting()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.let { lastWindowPackage = it }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    /** Starts or stops the local MCP server to match the user's setting. */
    @Synchronized
    fun applyServerSetting() {
        val enabled = AppSettings.isServerEnabled(this)
        if (enabled && server == null) {
            val protocol = McpProtocol(ToolRegistry(this))
            val s = LocalMcpServer(protocol, tokenProvider = { AppSettings.token(this) })
            try {
                s.start()
                server = s
                serverError = null
            } catch (e: Exception) {
                Log.e(TAG, "Local MCP server failed to start", e)
                serverError = "Could not start on port ${LocalMcpServer.DEFAULT_PORT} (${e.javaClass.simpleName})"
                s.stop()
            }
        } else if (!enabled) {
            stopServer()
        }
    }

    @Synchronized
    private fun stopServer() {
        server?.stop()
        server = null
    }

    private fun shutdown() {
        stopServer()
        if (instance === this) instance = null
    }

    companion object {
        private const val TAG = "PhoneControlService"

        /** Non-null while the user has the accessibility service enabled. */
        @Volatile
        var instance: PhoneControlService? = null
            private set
    }
}
