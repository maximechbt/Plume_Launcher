package dev.plume

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import org.bouncycastle.tls.BasicTlsPSKIdentity
import org.bouncycastle.tls.CipherSuite
import org.bouncycastle.tls.DTLSClientProtocol
import org.bouncycastle.tls.DTLSTransport
import org.bouncycastle.tls.PSKTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.UDPTransport
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom

/**
 * Hue Sync: the screen, shrunk to [W]×[H], drives the lights of a Hue entertainment area. Each light takes the
 * colour of the part of the screen nearest to where it sits, streamed to the bridge over DTLS about 50 times a second.
 * Runs while the screen is on; screen off stops the stream, so the lights go back to what they were.
 */
class HueSync : Service() {
    private lateinit var projection: MediaProjection
    private lateinit var thread: HandlerThread
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var stream: Thread? = null
    @Volatile private var alive = true
    @Volatile private var screenOn = true
    @Volatile private var target = FloatArray(0) // r, g, b (0 to 1) per channel, from the last frame
    @Volatile private var channels: List<HueChannel> = emptyList()

    private val prefs by lazy { getSharedPreferences("home", Context.MODE_PRIVATE) }

    /** The switch: off pauses the stream but keeps the capture, so the TV coming on can start it again with no prompt. */
    private fun on() = prefs.getBoolean("hue_on", false)

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            screenOn = i.action == Intent.ACTION_SCREEN_ON
            if (screenOn) prefs.edit().putBoolean("hue_on", true).apply() // the TV coming on turns the sync on
            stream?.interrupt() // wakes the stream loop to stop or start at once
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Foreground first, whatever comes next: Android stops an app whose started service never calls it.
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("hue", "Hue Sync", NotificationManager.IMPORTANCE_MIN))
        val note = Notification.Builder(this, "hue").setContentTitle("Hue Sync").setSmallIcon(R.drawable.ic_hue_on).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, note)
        starting = false
        if (instance === this) return START_NOT_STICKY
        val data = intent?.getParcelableExtra<Intent>(DATA) ?: run { stopSelf(); return START_NOT_STICKY }
        instance = this
        projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra(CODE, 0), data)
            ?: run { stopSelf(); return START_NOT_STICKY }
        thread = HandlerThread("hue-capture").apply { start() }
        val handler = Handler(thread.looper)
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stopSelf()
        }, handler)
        val r = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 2)
        val px = IntArray(W * H)
        r.setOnImageAvailableListener({ ir ->
            val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
            img.use {
                val plane = it.planes[0]
                val buf = plane.buffer
                for (y in 0 until H) for (x in 0 until W) {
                    val o = y * plane.rowStride + x * plane.pixelStride
                    px[y * W + x] = (buf.get(o).toInt() and 0xFF shl 16) or (buf.get(o + 1).toInt() and 0xFF shl 8) or (buf.get(o + 2).toInt() and 0xFF)
                }
            }
            target = hueColors(px, W, H, channels)
        }, handler)
        reader = r
        display = projection.createVirtualDisplay("plume-hue", W, H, 160, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler)
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        registerReceiver(screen, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) })
        stream = Thread(::streamLoop, "hue-stream").apply { start() }
        return START_NOT_STICKY
    }

    /** Connects while the screen is on, sends until it goes off or the link fails, then waits and tries again. */
    private fun streamLoop() {
        val bridge = HueBridge(prefs)
        while (alive) {
            if (!screenOn || !on()) { try { Thread.sleep(60_000) } catch (_: InterruptedException) {}; continue }
            val area = prefs.getString("hue_area", null) ?: return stopSelf()
            var started = false
            var socket: DatagramSocket? = null
            var dtls: DTLSTransport? = null
            try {
                channels = bridge.areas().first { it.id == area }.channels
                val ids = channels.map { it.id }.toIntArray()
                val identity = bridge.appId()
                bridge.stream(area, true)
                started = true
                socket = DatagramSocket().apply { connect(InetAddress.getByName(prefs.getString("hue_ip", null)), 2100) }
                val key = prefs.getString("hue_key", null)!!.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                val client = object : PSKTlsClient(BcTlsCrypto(SecureRandom()), BasicTlsPSKIdentity(identity, key)) {
                    override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.DTLSv12.only()
                    override fun getSupportedCipherSuites() = intArrayOf(CipherSuite.TLS_PSK_WITH_AES_128_GCM_SHA256)
                }
                dtls = DTLSClientProtocol().connect(client, UDPTransport(socket, 1400))
                // From the screen's colours, not black: easing up from black flashes the lights off, then on.
                val now = target.takeIf { it.size == ids.size * 3 }?.copyOf() ?: FloatArray(ids.size * 3)
                while (alive && screenOn && on()) {
                    val t = target
                    // Eased toward the frame's colours, so cuts fade quickly instead of flickering.
                    // Read each frame, so a change in settings shows at once.
                    val (slow, fast) = HUE_EASE.getValue(prefs.getString("hue_speed", "normal")!!)
                    val bright = prefs.getInt("hue_bright", 100) / 100f
                    if (t.size == now.size) hueEase(now, t, slow, fast)
                    val packet = hueStream(area, ids, FloatArray(now.size) { now[it] * bright })
                    dtls.send(packet, 0, packet.size)
                    Thread.sleep(FRAME_MS)
                }
            } catch (_: InterruptedException) { // screen off, switched off, new area or service stopping: stop this stream below
            } catch (e: Exception) {
                android.util.Log.w("HueSync", "stream failed, retrying", e)
                if (alive) try { Thread.sleep(3_000) } catch (_: InterruptedException) {}
            } finally {
                runCatching { dtls?.close() }
                socket?.close()
                if (started) runCatching {
                    bridge.stream(area, false)
                    // TV or sync off: the lights too. After the stop, which would otherwise put them back as they were.
                    if ((!screenOn || !on()) && alive) bridge.lights(area, false)
                }
            }
        }
    }

    override fun onDestroy() {
        alive = false
        if (instance === this) instance = null
        stream?.interrupt()
        if (::thread.isInitialized) {
            runCatching { unregisterReceiver(screen) }
            display?.release()
            reader?.close()
            projection.stop()
            thread.quitSafely()
        }
        super.onDestroy()
    }

    companion object {
        const val W = 64
        const val H = 36
        private const val FRAME_MS = 20L
        /** Per Reaction setting: the step toward the screen for small changes, and for a cut (see hueEase). */
        val HUE_EASE = linkedMapOf("soft" to (0.03f to 0.3f), "normal" to (0.08f to 0.6f), "fast" to (0.2f to 0.9f))
        val HUE_BRIGHT = listOf(25, 50, 75, 100)
        private const val CODE = "code"
        private const val DATA = "data"

        @Volatile private var instance: HueSync? = null
        @Volatile private var starting = false // asked to start, onStartCommand not run yet

        val running get() = starting || instance != null

        fun start(c: Context, code: Int, data: Intent) {
            starting = true
            c.startForegroundService(Intent(c, HueSync::class.java).putExtra(CODE, code).putExtra(DATA, data))
        }

        fun stop(c: Context) {
            starting = false
            instance = null
            c.stopService(Intent(c, HueSync::class.java))
        }

        /** Reconnects with the area now saved. */
        fun restream() = instance?.stream?.interrupt()
    }
}

/** Darker than this (0 to 255) on every pixel of a row or column, and it is a black bar. Video black is often 16. */
private const val BAR_LEVEL = 24
/** Colours are pushed this far from grey: a screen area's average is duller than what the eye remembers. */
private const val SATURATION = 1.4f
/** The dimmest the lights go, so a dark scene leaves a glow instead of switching them off and on. */
internal const val HUE_FLOOR = 0.04f

/**
 * One colour per channel from a [w]×[h] frame of 0xRRGGBB pixels: the average of the part of the picture nearest
 * the light. Black bars (a film in 21:9, a show in 4:3) are left out, so the lights at the edges follow the picture.
 * r, g, b in 0 to 1, three per channel.
 */
internal fun hueColors(px: IntArray, w: Int, h: Int, channels: List<HueChannel>): FloatArray {
    fun dark(p: Int) = maxOf(p shr 16 and 0xFF, p shr 8 and 0xFF, p and 0xFF) < BAR_LEVEL
    fun rowDark(y: Int) = (0 until w).all { dark(px[y * w + it]) }
    fun colDark(x: Int) = (0 until h).all { dark(px[it * w + x]) }
    // At most a quarter off each side: a black frame then stays black, and a dark scene keeps its middle.
    var top = 0; while (top < h / 4 && rowDark(top)) top++
    var bottom = h - 1; while (h - 1 - bottom < h / 4 && rowDark(bottom)) bottom--
    var left = 0; while (left < w / 4 && colDark(left)) left++
    var right = w - 1; while (w - 1 - right < w / 4 && colDark(right)) right--
    val cw = right - left + 1
    val chh = bottom - top + 1
    val out = FloatArray(channels.size * 3)
    channels.forEachIndexed { i, ch ->
        val cx = left + ((ch.x + 1) / 2 * (cw - 1)).toInt().coerceIn(0, cw - 1)
        val cy = top + ((1 - ch.z) / 2 * (chh - 1)).toInt().coerceIn(0, chh - 1) // z up is the top of the screen
        val rx = cw / 6
        val ry = chh / 4
        var r = 0L; var g = 0L; var b = 0L; var n = 0
        for (y in maxOf(top, cy - ry)..minOf(bottom, cy + ry)) for (x in maxOf(left, cx - rx)..minOf(right, cx + rx)) {
            val p = px[y * w + x]
            r += p shr 16 and 0xFF; g += p shr 8 and 0xFF; b += p and 0xFF; n++
        }
        vivid(r / (255f * n), g / (255f * n), b / (255f * n), out, i * 3)
    }
    return out
}

/** [r], [g], [b] pushed away from grey by [SATURATION], and never darker than [HUE_FLOOR], into [out] at [at]. */
private fun vivid(r: Float, g: Float, b: Float, out: FloatArray, at: Int) {
    val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
    val c = floatArrayOf(r, g, b).map { (l + (it - l) * SATURATION).coerceIn(0f, 1f) }
    val max = c.max()
    // Too dark: the same hue, lifted to the floor; no hue at all (black) is a dim white.
    val lift = if (max >= HUE_FLOOR) 1f else if (max > 0.001f) HUE_FLOOR / max else 0f
    for (k in 0..2) out[at + k] = if (lift == 0f) HUE_FLOOR else c[k] * lift
}

/** A change this big (0 to 1, on the channel's most changed colour) or more is a cut, and gets the [hueEase] fast step. */
private const val CUT = 0.3f

/**
 * One frame's step of each light in [now] toward [target]: small changes (grain, a slow pan) move by [slow], so the
 * lights stay calm; a cut moves by up to [fast], so they follow at once. In between, a smooth curve.
 */
internal fun hueEase(now: FloatArray, target: FloatArray, slow: Float, fast: Float) {
    for (ch in 0 until now.size / 3) {
        val i = ch * 3
        val d = (maxOf(Math.abs(target[i] - now[i]), Math.abs(target[i + 1] - now[i + 1]), Math.abs(target[i + 2] - now[i + 2])) / CUT).coerceAtMost(1f)
        val ease = slow + (fast - slow) * d * d * (3 - 2 * d)
        for (k in i..i + 2) now[k] += (target[k] - now[k]) * ease
    }
}

/** A HueStream v2 message: header, the area's id, then per channel its id and 16-bit r, g, b. */
internal fun hueStream(area: String, ids: IntArray, rgb: FloatArray): ByteArray {
    val head = "HueStream".toByteArray(Charsets.US_ASCII) + byteArrayOf(2, 0, 0, 0, 0, 0, 0) + area.toByteArray(Charsets.US_ASCII)
    val body = ByteArray(ids.size * 7)
    ids.forEachIndexed { i, id ->
        body[i * 7] = id.toByte()
        for (c in 0..2) {
            val v = (rgb[i * 3 + c].coerceIn(0f, 1f) * 65535).toInt()
            body[i * 7 + 1 + c * 2] = (v shr 8).toByte()
            body[i * 7 + 2 + c * 2] = v.toByte()
        }
    }
    return head + body
}
