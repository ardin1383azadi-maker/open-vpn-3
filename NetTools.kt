package com.ovpntester.app

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

data class PingOut(val ping: Double?, val jitter: Double?, val okPct: Double)

object NetTools {
    private val PING_TARGETS = listOf("1.1.1.1" to 443, "8.8.8.8" to 443, "9.9.9.9" to 443)
    private val DOWNLOAD_URLS = listOf(
        "https://speed.cloudflare.com/__down?bytes=50000000",
        "https://speed.cloudflare.com/__down?bytes=25000000",
        "https://proof.ovh.net/files/100Mb.dat",
        "https://proof.ovh.net/files/10Mb.dat",
    )
    private const val UPLOAD_URL = "https://speed.cloudflare.com/__up"
    private const val THREADS = 4
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"

    // همان فرمول امتیازدهی نسخه ویندوز
    fun score(ping: Double?, jitter: Double?, dl: Double?, ul: Double?, stability: Double): Double {
        val pingScore = if (ping != null && ping >= 0) (100.0 - (ping - 20.0) * (100.0 / 330.0)).coerceIn(0.0, 100.0) else 0.0
        val jitterScore = if (jitter != null && jitter >= 0) (100.0 - (jitter - 2.0) * (100.0 / 58.0)).coerceIn(0.0, 100.0) else 0.0
        val dlScore = ((max(0.0, dl ?: 0.0) / 100.0).pow(0.55) * 100.0).coerceIn(0.0, 100.0)
        val ulScore = ((max(0.0, ul ?: 0.0) / 50.0).pow(0.55) * 100.0).coerceIn(0.0, 100.0)
        val stab = stability.coerceIn(0.0, 100.0)
        val total = 0.28 * pingScore + 0.17 * jitterScore + 0.25 * dlScore + 0.12 * ulScore + 0.18 * stab
        return Math.round(total * 10.0) / 10.0
    }

    private fun tcpPing(host: String, port: Int, timeoutMs: Int): Double? {
        val s = Socket()
        val t0 = System.nanoTime()
        return try {
            s.connect(InetSocketAddress(host, port), timeoutMs)
            (System.nanoTime() - t0) / 1e6
        } catch (_: Exception) {
            null
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun httpGet(url: String, timeoutMs: Int): String? {
        var c: HttpURLConnection? = null
        return try {
            c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", UA)
            if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else null
        } catch (_: Exception) {
            null
        } finally {
            c?.disconnect()
        }
    }

    /** (ip, country, city) با چند سرویس پشتیبان و سقف زمانی کلی */
    fun fetchIpInfo(maxTotalSec: Double = 9.0): Triple<String, String, String> {
        val deadline = System.nanoTime() + (maxTotalSec * 1e9).toLong()
        fun left() = (deadline - System.nanoTime()) / 1e6

        val jsonServices: List<Pair<String, (JSONObject) -> Triple<String, String, String>>> = listOf(
            "https://ipwho.is/" to { d: JSONObject ->
                if (d.optBoolean("success", true)) Triple(d.optString("ip"), d.optString("country"), d.optString("city"))
                else Triple("", "", "")
            },
            "https://ipinfo.io/json" to { d: JSONObject -> Triple(d.optString("ip"), d.optString("country"), d.optString("city")) },
            "https://api.ip.sb/geoip" to { d: JSONObject -> Triple(d.optString("ip"), d.optString("country"), d.optString("city")) },
            "https://ifconfig.co/json" to { d: JSONObject -> Triple(d.optString("ip"), d.optString("country"), d.optString("city")) },
        )
        for ((url, parse) in jsonServices) {
            if (left() < 800) break
            val body = httpGet(url, min(3500.0, left()).toInt()) ?: continue
            try {
                val r = parse(JSONObject(body))
                if (r.first.isNotBlank()) return r
            } catch (_: Exception) {}
        }
        if (left() > 800) {
            val body = httpGet("https://1.1.1.1/cdn-cgi/trace", min(3000.0, left()).toInt())
            if (body != null) {
                var ip = ""; var loc = ""
                body.lines().forEach {
                    if (it.startsWith("ip=")) ip = it.substring(3).trim()
                    if (it.startsWith("loc=")) loc = it.substring(4).trim()
                }
                if (ip.isNotBlank()) return Triple(ip, loc, "")
            }
        }
        return Triple("", "", "")
    }

    /** بلوکه‌کننده؛ داخل Dispatchers.IO صدا زده شود */
    fun pingPhase(durationSec: Double, shouldStop: () -> Boolean): PingOut {
        val samples = ArrayList<Double>()
        var attempts = 0
        var idx = 0
        val deadline = System.nanoTime() + (max(1.0, durationSec) * 1e9).toLong()
        while (System.nanoTime() < deadline && !shouldStop()) {
            val (h, p) = PING_TARGETS[idx++ % PING_TARGETS.size]
            attempts++
            val remMs = max(300.0, min(1500.0, (deadline - System.nanoTime()) / 1e6))
            tcpPing(h, p, remMs.toInt())?.let { samples.add(it) }
            Thread.sleep(250)
        }
        if (attempts == 0) return PingOut(null, null, 0.0)
        val ok = samples.size.toDouble() / attempts * 100.0
        if (samples.isEmpty()) return PingOut(null, null, ok)
        val avg = samples.average()
        val jit = if (samples.size >= 2) (1 until samples.size).map { Math.abs(samples[it] - samples[it - 1]) }.average() else 0.0
        return PingOut(Math.round(avg * 10.0) / 10.0, Math.round(jit * 10.0) / 10.0, Math.round(ok * 10.0) / 10.0)
    }

    private fun trimmedMbps(s: List<Pair<Double, Long>>): Double? {
        if (s.size < 2) return null
        val rates = ArrayList<Double>()
        for (i in 1 until s.size) {
            val dt = s[i].first - s[i - 1].first
            val db = s[i].second - s[i - 1].second
            if (dt >= 0.05 && db >= 0) rates.add(db * 8.0 / (dt * 1_000_000.0))
        }
        if (rates.isEmpty()) {
            val dt = s.last().first - s.first().first
            val db = s.last().second - s.first().second
            return if (dt > 0 && db > 0) Math.round(db * 8.0 / (dt * 1_000_000.0) * 100.0) / 100.0 else null
        }
        val steady = if (rates.size >= 5) rates.drop(max(1, rates.size / 4)) else rates
        val sorted = steady.sorted()
        val core = if (sorted.size >= 6) sorted.subList(sorted.size / 5, sorted.size - max(1, sorted.size / 10)) else sorted
        val use = if (core.isEmpty()) sorted else core
        return Math.round(use.average() * 100.0) / 100.0
    }

    /** تست چندرشته‌ای دانلود/آپلود؛ بلوکه‌کننده */
    fun transferPhase(upload: Boolean, durationSec: Double, shouldStop: () -> Boolean): Double? {
        val total = AtomicLong(0)
        val running = AtomicBoolean(true)
        val chunk = ByteArray(64 * 1024).also { Random.nextBytes(it) }

        repeat(THREADS) { i ->
            thread(isDaemon = true) {
                var idx = i
                val buf = ByteArray(64 * 1024)
                while (running.get()) {
                    var c: HttpURLConnection? = null
                    try {
                        if (!upload) {
                            c = URL(DOWNLOAD_URLS[idx++ % DOWNLOAD_URLS.size]).openConnection() as HttpURLConnection
                            c.connectTimeout = 4000; c.readTimeout = 4000
                            c.setRequestProperty("User-Agent", UA)
                            c.inputStream.use { ins ->
                                while (running.get()) {
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    total.addAndGet(n.toLong())
                                }
                            }
                        } else {
                            val size = 4_000_000
                            c = URL(UPLOAD_URL).openConnection() as HttpURLConnection
                            c.connectTimeout = 4000; c.readTimeout = 6000
                            c.requestMethod = "POST"; c.doOutput = true
                            c.setRequestProperty("User-Agent", UA)
                            c.setFixedLengthStreamingMode(size)
                            c.outputStream.use { os ->
                                var sent = 0
                                while (sent < size && running.get()) {
                                    val n = min(chunk.size, size - sent)
                                    os.write(chunk, 0, n)
                                    sent += n
                                    total.addAndGet(n.toLong())
                                }
                            }
                            if (running.get()) c.responseCode
                        }
                    } catch (_: Exception) {
                        try { Thread.sleep(150) } catch (_: Exception) {}
                    } finally {
                        try { c?.disconnect() } catch (_: Exception) {}
                    }
                }
            }
        }

        val start = System.nanoTime()
        val deadline = start + (max(1.5, durationSec) * 1e9).toLong()
        val samples = ArrayList<Pair<Double, Long>>()
        samples.add(0.0 to 0L)
        while (System.nanoTime() < deadline && !shouldStop()) {
            Thread.sleep(250)
            samples.add((System.nanoTime() - start) / 1e9 to total.get())
        }
        running.set(false)
        return trimmedMbps(samples)
    }
}
