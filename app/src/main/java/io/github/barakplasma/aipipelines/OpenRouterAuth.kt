package io.github.barakplasma.aipipelines

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * OpenRouter sign-in: OAuth PKCE with a one-shot loopback listener (OpenRouter allows http://localhost:<any port>).
 * The result is a normal user-controlled API key the user can revoke at openrouter.ai/settings/keys.
 * shortcut: listener lives in the app process, so the app must survive while the browser is open (minutes); use a foreground service if that fails.
 */
object OpenRouterAuth {
    const val BASE_URL = "https://openrouter.ai/api/v1"
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    fun challenge(verifier: String): String = b64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

    /** `GET /callback?code=abc HTTP/1.1` -> `abc`; null for anything else (favicon probes, errors). */
    fun parseCode(requestLine: String): String? {
        val m = Regex("^GET /callback\\?(\\S*) HTTP/").find(requestLine) ?: return null
        return m.groupValues[1].split('&').map { it.split('=', limit = 2) }
            .firstOrNull { it[0] == "code" && it.size == 2 }?.let { URLDecoder.decode(it[1], "UTF-8") }
    }

    /** Opens the browser, waits for the redirect, trades the code for a key. Throws with a readable message on failure. */
    suspend fun signIn(context: Context): String = withContext(Dispatchers.IO) {
        val verifier = b64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val callback = "http://localhost:${server.localPort}/callback"
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://openrouter.ai/auth?callback_url=${Uri.encode(callback)}&code_challenge=${challenge(verifier)}&code_challenge_method=S256")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            server.soTimeout = 300_000 // accept() ignores coroutine cancellation, so time out on the socket
            var code: String? = null
            while (code == null) server.accept().use { s ->
                code = parseCode(s.getInputStream().bufferedReader().readLine().orEmpty())
                val page = if (code != null) "Signed in. You can return to AI Pipelines." else "Not the sign-in callback."
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\n$page".toByteArray())
            }
            exchange(code!!, verifier)
        }
    }

    private fun exchange(code: String, verifier: String): String {
        val c = URL("$BASE_URL/auth/keys").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 30_000; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("code", code).put("code_verifier", verifier).put("code_challenge_method", "S256").toString().toByteArray()) }
            val body = (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (c.responseCode !in 200..299) error("OpenRouter sign-in failed: HTTP ${c.responseCode} ${body.take(200)}")
            return JSONObject(body).getString("key")
        } finally { c.disconnect() }
    }
}
