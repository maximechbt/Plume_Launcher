package dev.plume

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** A light of an entertainment area: its stream channel and where it sits (x: left -1 to right 1, z: bottom -1 to top 1). */
internal class HueChannel(val id: Int, val x: Double, val z: Double)

internal class HueArea(val id: String, val name: String, val channels: List<HueChannel>)

/**
 * The Hue bridge's REST side, over HTTPS. Its certificate is self-signed, so the first one seen is pinned in
 * "hue_cert" and any other is refused afterwards. Forgetting the bridge clears the pin. Network calls: never on the main thread.
 */
internal class HueBridge(private val prefs: SharedPreferences) {
    private val ip get() = prefs.getString("hue_ip", null) ?: throw IOException("No Hue bridge")

    private val tls by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val seen = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).joinToString("") { "%02x".format(it) }
                    val pinned = prefs.getString("hue_cert", null)
                    if (pinned == null) prefs.edit().putString("hue_cert", seen).apply()
                    else if (pinned != seen) throw CertificateException("Hue bridge certificate changed")
                }
            }), SecureRandom())
        }.socketFactory
    }

    private fun call(method: String, path: String, body: JSONObject? = null): Pair<String, HttpsURLConnection> {
        val c = URL("https://$ip$path").openConnection() as HttpsURLConnection
        c.sslSocketFactory = tls
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true } // the certificate names the bridge id, not its IP; it is pinned instead
        c.connectTimeout = 3_000
        c.readTimeout = 5_000
        c.requestMethod = method
        prefs.getString("hue_user", null)?.let { c.setRequestProperty("hue-application-key", it) }
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val text = (if (c.responseCode < 400) c.inputStream else c.errorStream ?: throw IOException("HTTP ${c.responseCode}"))
            .bufferedReader().use { it.readText() }
        if (c.responseCode >= 400) throw IOException("HTTP ${c.responseCode}: $text")
        return text to c
    }

    /** One try at pairing: true once the bridge's button was pressed, and the keys are saved. */
    fun pair(): Boolean {
        val reply = JSONArray(call("POST", "/api", JSONObject().put("devicetype", "plume#shield").put("generateclientkey", true)).first)
            .getJSONObject(0)
        val ok = reply.optJSONObject("success") ?: return false
        prefs.edit().putString("hue_user", ok.getString("username")).putString("hue_key", ok.getString("clientkey")).apply()
        return true
    }

    /** The PSK identity for the stream. */
    fun appId(): String = call("GET", "/auth/v1").second.getHeaderField("hue-application-id") ?: throw IOException("No application id")

    fun areas(): List<HueArea> {
        val data = JSONObject(call("GET", "/clip/v2/resource/entertainment_configuration").first).getJSONArray("data")
        return (0 until data.length()).map { i ->
            val a = data.getJSONObject(i)
            val ch = a.getJSONArray("channels")
            HueArea(a.getString("id"), a.getJSONObject("metadata").getString("name"), (0 until ch.length()).map { j ->
                val c = ch.getJSONObject(j)
                val p = c.getJSONObject("position")
                HueChannel(c.getInt("channel_id"), p.getDouble("x"), p.getDouble("z"))
            })
        }
    }

    fun stream(area: String, on: Boolean) {
        call("PUT", "/clip/v2/resource/entertainment_configuration/$area", JSONObject().put("action", if (on) "start" else "stop"))
    }

    /** Switches every light of [area] on or off. */
    fun lights(area: String, on: Boolean) {
        val ls = JSONObject(call("GET", "/clip/v2/resource/entertainment_configuration/$area").first)
            .getJSONArray("data").getJSONObject(0).getJSONArray("light_services")
        for (i in 0 until ls.length())
            call("PUT", "/clip/v2/resource/light/${ls.getJSONObject(i).getString("rid")}", JSONObject().put("on", JSONObject().put("on", on)))
    }

    companion object {
        /** The bridges Signify's cloud saw on this network, as LAN addresses. */
        fun discover(): List<String> {
            // shortcut: cloud discovery only (needs internet); add mDNS (_hue._tcp) if it ever finds nothing.
            val c = URL("https://discovery.meethue.com/").openConnection() as HttpsURLConnection
            c.connectTimeout = 5_000
            c.readTimeout = 5_000
            val list = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
            return (0 until list.length()).map { list.getJSONObject(it).getString("internalipaddress") }
        }
    }
}
