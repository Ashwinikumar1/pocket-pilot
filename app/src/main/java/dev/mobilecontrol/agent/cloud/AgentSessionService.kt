package dev.mobilecontrol.agent.cloud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.IBinder
import android.util.Log
import dev.mobilecontrol.agent.AppSettings
import dev.mobilecontrol.agent.MainActivity
import dev.mobilecontrol.agent.control.PhoneControlService
import dev.mobilecontrol.agent.mcp.McpProtocol
import dev.mobilecontrol.agent.mcp.ToolRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * One voice session with the cloud agent: mic up, agent voice down, and the agent's MCP
 * tool calls answered locally, all over ONE outbound WebSocket (the phone dials out, so
 * it works behind any NAT).
 *
 * Runs as a foreground service of type "microphone" with a visible notification: Android
 * only allows background mic use this way, and the user can always see and stop it.
 */
class AgentSessionService : Service() {

    private var socket: WebSocket? = null
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private val playQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = false
    private val mcpWorkers = Executors.newSingleThreadExecutor()   // one UI action at a time
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSession("Stopped")
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        startInForeground()

        val control = PhoneControlService.instance
        val url = AppSettings.cloudUrl(this)
        val token = AppSettings.deviceToken(this)
        when {
            control == null -> return fail("Turn on Pocket Pilot control in Accessibility first")
            !AppSettings.isAllowedCloudUrl(url) -> return fail("Cloud URL must start with wss://")
            token.length < 32 -> return fail("Device token missing")
        }
        val protocol = McpProtocol(ToolRegistry(control!!))
        running = true
        setStatus("Connecting…")
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").apply {
            // Cloud Run IAM (the service is private, not public): Google ID token in the
            // header Cloud Run reserves for it, leaving Authorization for the device token.
            AppSettings.cloudIdToken(this@AgentSessionService).takeIf { it.isNotBlank() }
                ?.let { header("X-Serverless-Authorization", "Bearer $it") }
        }.build()
        socket = client.newWebSocket(request, Listener(protocol))
        return START_NOT_STICKY
    }

    private inner class Listener(private val protocol: McpProtocol) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val device = Build.MODEL.replace(Regex("[^A-Za-z0-9_-]"), "").take(32).ifBlank { "phone" }
            webSocket.send(JSONObject().put("type", "hello").put("device", device)
                .put("timezone", TimeZone.getDefault().id).toString())
            setStatus("Connected, starting agent…")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
            when (msg.optString("type")) {
                "mcp" -> {
                    val req = msg.optJSONObject("msg") ?: return
                    mcpWorkers.execute {
                        val reply = protocol.handle(req.toString()) ?: return@execute
                        webSocket.send(JSONObject().put("type", "mcp").put("msg", JSONObject(reply)).toString())
                    }
                }
                "ready" -> { startAudio(webSocket); setStatus("Listening — speak now") }
                "interrupted" -> flushPlayback()
                "transcript" -> setStatus(
                    (if (msg.optString("role") == "user") "You: " else "Agent: ") + msg.optString("text").take(120))
                "tool" -> setStatus("Working: ${msg.optString("name")}")
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size in 1..(256 * 1024)) playQueue.offer(bytes.toByteArray())
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = stopSession("Session ended")

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(TAG, "Cloud link failed: ${t.javaClass.simpleName} (HTTP ${response?.code})")
            stopSession(failureMessage(response))
        }
    }

    /**
     * Cloud Run's front door and our own server can both answer 401, for different reasons.
     * Cloud Run adds `WWW-Authenticate: Bearer error="invalid_token"` when the Google sign-in
     * token is expired or invalid; our server's device-token check never sends that header.
     */
    private fun failureMessage(response: Response?): String {
        val code = response?.code ?: return "Connection failed. Check the internet connection."
        val edgeRejected = response.header("WWW-Authenticate")?.contains("invalid_token", ignoreCase = true) == true
        return when {
            code == 401 && edgeRejected -> "Google sign-in expired. Reconnect the phone to the laptop to re-pair."
            code == 401 -> "Rejected: wrong device token. Re-pair the phone."
            code == 403 -> "Google sign-in missing. Reconnect the phone to the laptop to re-pair."
            code == 404 -> "Cloud agent not found. Check the cloud URL in Settings."
            code >= 500 -> "Cloud agent is unavailable right now. Try again in a minute."
            else -> "Connection failed (HTTP $code)."
        }
    }

    // ---------- Audio ----------

    @Suppress("MissingPermission") // RECORD_AUDIO is checked by MainActivity before starting
    private fun startAudio(ws: WebSocket) {
        if (recorder != null) return
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.mode = AudioManager.MODE_IN_COMMUNICATION            // enables echo cancellation path
        routeToSpeaker(am)

        val inBuf = maxOf(AudioRecord.getMinBufferSize(IN_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT), CHUNK_BYTES * 4)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, IN_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBuf)
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.enabled = true
        recorder = rec

        val outBuf = maxOf(AudioTrack.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT), OUT_RATE)           // ~0.5 s
        player = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(OUT_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(outBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().also { it.play() }

        rec.startRecording()
        Thread({
            val buf = ByteArray(CHUNK_BYTES)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) ws.send(buf.copyOf(n).toByteString())
            }
        }, "mic").start()
        Thread({
            while (running) {
                val chunk = playQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                player?.write(chunk, 0, chunk.size)
            }
        }, "speaker").start()
    }

    private fun routeToSpeaker(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { am.setCommunicationDevice(it) }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
        }
    }

    /** Barge-in: drop whatever the agent was still going to say. */
    private fun flushPlayback() {
        playQueue.clear()
        player?.let { it.pause(); it.flush(); it.play() }
    }

    // ---------- Lifecycle ----------

    private fun fail(message: String): Int {
        stopSession(message)
        return START_NOT_STICKY
    }

    @Synchronized
    private fun stopSession(status: String) {
        val wasRunning = running
        running = false
        socket?.let { runCatching { it.send(JSONObject().put("type", "bye").toString()); it.close(1000, "bye") } }
        socket = null
        recorder?.let { runCatching { it.stop() }; it.release() }
        recorder = null
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        playQueue.clear()
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
        am.mode = AudioManager.MODE_NORMAL
        setStatus(status)
        if (wasRunning || status.isNotEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (running) stopSession("Stopped")
        mcpWorkers.shutdownNow()
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Agent session", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1,
            Intent(this, AgentSessionService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Pocket Pilot is listening")
            .setContentText("Tap Stop to end. The agent can use your phone while this is on.")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun setStatus(s: String) {
        status = s
        statusListener?.invoke(s)
    }

    companion object {
        private const val TAG = "AgentSession"
        private const val CHANNEL = "agent_session"
        private const val NOTIF_ID = 42
        const val ACTION_STOP = "dev.mobilecontrol.agent.STOP_SESSION"
        private const val IN_RATE = 16_000
        private const val OUT_RATE = 24_000
        private const val CHUNK_BYTES = 3_200          // 100 ms of 16 kHz PCM16

        @Volatile var status: String = "Not connected"
            private set
        @Volatile var statusListener: ((String) -> Unit)? = null

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, AgentSessionService::class.java))
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, AgentSessionService::class.java).setAction(ACTION_STOP))
    }
}
