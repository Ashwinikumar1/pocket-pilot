package dev.mobilecontrol.agent

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.security.SecureRandom

/**
 * App-private settings. The MCP bearer token lives in the app's private storage
 * (not readable by other apps; backups are disabled in the manifest).
 *
 * TODO(security): for production, wrap the token with an Android Keystore key, or drop it
 * entirely once the phone authenticates to Cloud Run with a Google/Firebase ID token.
 */
object AppSettings {
    private const val PREFS = "phone_agent"
    private const val KEY_TOKEN = "mcp_token"
    private const val KEY_SERVER_ENABLED = "server_enabled"

    private val random = SecureRandom()

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun token(ctx: Context): String =
        prefs(ctx).getString(KEY_TOKEN, null) ?: regenerateToken(ctx)

    /** 256-bit random token, URL-safe base64. Old token stops working immediately. */
    @Synchronized
    fun regenerateToken(ctx: Context): String {
        val bytes = ByteArray(32).also { random.nextBytes(it) }
        val token = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        prefs(ctx).edit().putString(KEY_TOKEN, token).commit()
        return token
    }

    fun isServerEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SERVER_ENABLED, false)

    fun setServerEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SERVER_ENABLED, enabled).commit()
    }

    // --- Cloud voice agent ---------------------------------------------------------
    // Stored in a small private file (files/cloud.json), re-read on every use, so the
    // pairing script can update it over adb without restarting the app (restarting can make
    // some phones switch the accessibility service off).
    private fun cloudFile(ctx: Context) = java.io.File(ctx.applicationContext.filesDir, "cloud.json")

    private fun cloud(ctx: Context): org.json.JSONObject =
        runCatching { org.json.JSONObject(cloudFile(ctx).readText()) }.getOrDefault(org.json.JSONObject())

    fun cloudUrl(ctx: Context): String = cloud(ctx).optString("cloud_url")
    fun deviceToken(ctx: Context): String = cloud(ctx).optString("device_token")

    /**
     * Optional Google ID token for Cloud Run IAM (sent as X-Serverless-Authorization, so the
     * app's own Authorization header still carries the device token). Short-lived (~1 h).
     * TODO(security): replace with Sign in with Google (Credential Manager) + Cloud Run custom audience.
     */
    fun cloudIdToken(ctx: Context): String = cloud(ctx).optString("cloud_id_token")

    @Synchronized
    fun setCloud(ctx: Context, url: String, token: String) {
        val json = cloud(ctx).put("cloud_url", url.trim()).put("device_token", token.trim())
        cloudFile(ctx).writeText(json.toString())
    }

    /**
     * wss:// anywhere, or ws:// only to this phone's loopback (local testing via `adb reverse`).
     * The device token is a bearer credential: never send it unencrypted over a network.
     */
    fun isAllowedCloudUrl(url: String): Boolean {
        val u = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        return when (u.scheme?.lowercase()) {
            "wss" -> !u.host.isNullOrBlank()
            "ws" -> u.host == "127.0.0.1" || u.host == "localhost"
            else -> false
        }
    }
}
