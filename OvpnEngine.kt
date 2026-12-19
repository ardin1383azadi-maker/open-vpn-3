package com.ovpntester.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import de.blinkt.openvpn.api.IOpenVPNAPIService
import de.blinkt.openvpn.api.IOpenVPNStatusCallback
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

data class TestResult(
    val fileName: String,
    val status: String = "ناموفق",
    val success: Boolean = false,
    val pingMs: Double? = null,
    val jitterMs: Double? = null,
    val dl: Double? = null,
    val ul: Double? = null,
    val stability: Double = 0.0,
    val score: Double = 0.0,
    val ip: String = "",
    val country: String = "",
    val city: String = "",
    val error: String = "",
)

/** کنترل اپ رسمی «OpenVPN for Android» از طریق AIDL */
class OvpnEngine(private val ctx: Context) {

    private var service: IOpenVPNAPIService? = null
    private var bound = false
    private val events = Channel<Pair<String, String>>(Channel.UNLIMITED)

    private val callback = object : IOpenVPNStatusCallback.Stub() {
        override fun newStatus(uuid: String?, state: String?, message: String?, level: String?) {
            events.trySend((state ?: "") to (level ?: ""))
        }
    }

    private var pendingBind: CompletableDeferred<Boolean>? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IOpenVPNAPIService.Stub.asInterface(binder)
            try { service?.registerStatusCallback(callback) } catch (_: Exception) {}
            pendingBind?.complete(true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    fun api(): IOpenVPNAPIService? = service

    suspend fun bind(): Boolean {
        if (service != null) return true
        val d = CompletableDeferred<Boolean>()
        pendingBind = d
        val i = Intent(IOpenVPNAPIService::class.java.name).setPackage("de.blinkt.openvpn")
        val ok = try { ctx.bindService(i, conn, Context.BIND_AUTO_CREATE) } catch (_: Exception) { false }
        if (!ok) return false
        bound = true
        return withTimeoutOrNull(8000) { d.await() } ?: false
    }

    fun release() {
        try { service?.unregisterStatusCallback(callback) } catch (_: Exception) {}
        if (bound) try { ctx.unbindService(conn) } catch (_: Exception) {}
        bound = false; service = null
    }

    private fun drain() { while (events.tryReceive().isSuccess) { /* discard */ } }

    private fun inlineConfig(raw: String, user: String, pass: String): String {
        if (user.isBlank()) return raw
        val block = "<auth-user-pass>\n$user\n$pass\n</auth-user-pass>"
        val re = Regex("(?m)^\\s*auth-user-pass.*$")
        return if (re.containsMatchIn(raw)) raw.replace(re, Regex.escapeReplacement(block)) else raw + "\n" + block + "\n"
    }

    suspend fun disconnectAndWait() {
        try { service?.disconnect() } catch (_: Exception) {}
        withTimeoutOrNull(6000) {
            while (true) {
                val e = events.receive()
                if (e.first == "NOPROCESS" || e.second == "LEVEL_NOTCONNECTED") break
            }
        }
        delay(3000)
    }

    suspend fun testOne(
        fileName: String,
        rawConfig: String,
        user: String,
        pass: String,
        durationSec: Int,
        log: (String) -> Unit,
        status: (String) -> Unit,
    ): TestResult {
        val svc = service ?: return TestResult(fileName, "خطا", error = "سرویس OpenVPN وصل نیست")
        drain()
        try {
            svc.startVPN(inlineConfig(rawConfig, user, pass))
        } catch (e: Exception) {
            return TestResult(fileName, "خطا", error = e.message ?: "startVPN failed")
        }

        // ۱) انتظار برای اتصال
        var connected = false
        var error = ""
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 30_000) {
            val e = withTimeoutOrNull(1000) { events.receive() } ?: continue
            val (state, level) = e
            if (state == "CONNECTED" || level == "LEVEL_CONNECTED") { connected = true; break }
            if (state.contains("AUTH_FAILED") || level == "LEVEL_AUTH_FAILED") { error = "خطای نام کاربری/رمز (AUTH_FAILED)"; break }
            if (state == "NOPROCESS" && System.currentTimeMillis() - t0 > 5000) { error = "اتصال قطع شد"; break }
        }
        if (!connected) {
            if (error.isEmpty()) error = "Timeout در اتصال"
            log("  ✖ $fileName: $error")
            return TestResult(fileName, "خطای اتصال", error = error)
        }

        // ۲) پایش قطع شدن تونل هم‌زمان با تست‌ها
        return coroutineScope {
            var dropped = false
            val watcher = launch {
                for ((state, level) in events) {
                    if (state in setOf("NOPROCESS", "EXITING", "RECONNECTING", "AUTH_FAILED") ||
                        level == "LEVEL_NOTCONNECTED" || level == "LEVEL_NONETWORK"
                    ) dropped = true
                }
            }
            try {
                delay(2500) // پایدار شدن مسیر و DNS
                val ip = withContext(Dispatchers.IO) { NetTools.fetchIpInfo() }
                val loc = listOf(ip.second, ip.third).filter { it.isNotBlank() }.joinToString(" / ")
                log(if (ip.first.isNotBlank()) "  ✔ متصل شد • IP: ${ip.first}" + (if (loc.isNotBlank()) " ($loc)" else "")
                    else "  ✔ متصل شد (لوکیشن IP دریافت نشد)")

                val dur = durationSec.toDouble()
                val pingDur = maxOf(1.5, dur * 0.25)
                val dlDur = maxOf(2.8, dur * 0.43)
                val ulDur = maxOf(2.4, dur * 0.32)
                val stop = { !isActive }

                status("پینگ و جیتر: $fileName")
                val p = withContext(Dispatchers.IO) { NetTools.pingPhase(pingDur, stop) }
                status("دانلود: $fileName")
                val dl = withContext(Dispatchers.IO) { NetTools.transferPhase(false, dlDur, stop) }
                status("آپلود: $fileName")
                val ul = withContext(Dispatchers.IO) { NetTools.transferPhase(true, ulDur, stop) }

                var stab = p.okPct
                if (p.jitter != null && p.ping != null && p.ping > 0) stab -= minOf(35.0, p.jitter / p.ping * 40.0)
                if (dl == null) stab -= 12.0
                if (ul == null) stab -= 8.0
                if (dropped) stab = minOf(stab, 30.0)
                stab = Math.round(stab.coerceIn(0.0, 100.0) * 10.0) / 10.0

                val ok = !dropped && (p.ping != null || dl != null)
                val score = NetTools.score(p.ping, p.jitter, dl, ul, stab)
                log("  ★ امتیاز: $score | Ping: ${p.ping} | Jitter: ${p.jitter} | DL: $dl | UL: $ul | پایداری: $stab%")
                TestResult(
                    fileName, if (ok) "موفق" else if (dropped) "قطع اتصال" else "ضعیف/ناپایدار", ok,
                    p.ping, p.jitter, dl, ul, stab, score, ip.first, ip.second, ip.third,
                )
            } finally {
                watcher.cancel()
            }
        }
    }
}
