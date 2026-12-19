package com.ovpntester.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.util.Locale

data class OvpnItem(val uri: Uri, val name: String)

private val BG = Color(0xFF0B0F1A)
private val CARD = Color(0xFF141A2B)
private val CYAN = Color(0xFF00F0FF)
private val PURPLE = Color(0xFFA855F7)
private val PINK = Color(0xFFFF3DAE)
private val MUTED = Color(0xFF8B95B5)

class MainActivity : ComponentActivity() {

    private lateinit var engine: OvpnEngine

    private val files = mutableStateListOf<OvpnItem>()
    private val results = mutableStateListOf<TestResult>()
    private val logLines = mutableStateListOf<String>()
    private var running by mutableStateOf(false)
    private var statusText by mutableStateOf("آماده")
    private var progress by mutableStateOf(0f)
    private var duration by mutableStateOf(10)
    private var user by mutableStateOf("")
    private var pass by mutableStateOf("")
    private var job: Job? = null
    private var pendingPerm: CompletableDeferred<Boolean>? = null

    private val permLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        pendingPerm?.complete(it.resultCode == RESULT_OK)
    }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { addUris(it) }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { if (it != null) addFolder(it) }
    private val createCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { if (it != null) writeCsv(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = OvpnEngine(applicationContext)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(colorScheme = darkColorScheme(primary = CYAN, background = BG, surface = CARD)) {
                    Surface(color = BG, modifier = Modifier.fillMaxSize()) { Screen() }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        engine.release()
    }

    // ---------------------------------------------------------------- منطق

    private fun log(t: String) {
        logLines.add(t)
        if (logLines.size > 80) logLines.removeAt(0)
    }

    private fun addUris(uris: List<Uri>) {
        var n = 0
        for (u in uris) {
            val name = DocumentFile.fromSingleUri(this, u)?.name ?: u.lastPathSegment ?: "config.ovpn"
            if (!name.endsWith(".ovpn", true)) continue
            if (files.none { it.uri == u }) { files.add(OvpnItem(u, name)); n++ }
        }
        log("$n فایل اضافه شد")
    }

    private fun addFolder(tree: Uri) {
        val dir = DocumentFile.fromTreeUri(this, tree) ?: return
        val found = dir.listFiles().filter { it.isFile && (it.name ?: "").endsWith(".ovpn", true) }
        var n = 0
        for (f in found.sortedBy { it.name }) {
            if (files.none { it.uri == f.uri }) { files.add(OvpnItem(f.uri, f.name ?: "config.ovpn")); n++ }
        }
        log("$n فایل از پوشه اضافه شد")
    }

    private fun writeCsv(uri: Uri) {
        val sb = StringBuilder("\uFEFF")
        sb.append("File,Status,Score,Ping(ms),Jitter(ms),Download(Mbps),Upload(Mbps),Stability(%),IP,Country,City,Error\n")
        for (r in results) {
            sb.append(listOf(r.fileName, r.status, r.score, r.pingMs ?: "", r.jitterMs ?: "", r.dl ?: "", r.ul ?: "",
                r.stability, r.ip, r.country, r.city, r.error).joinToString(",") { "\"" + it.toString().replace("\"", "\"\"") + "\"" })
            sb.append('\n')
        }
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(sb.toString().toByteArray(Charsets.UTF_8)) }
            log("CSV ذخیره شد")
        } catch (e: Exception) { log("خطا در ذخیره CSV: ${e.message}") }
    }

    private suspend fun askPerm(i: Intent): Boolean {
        val d = CompletableDeferred<Boolean>()
        pendingPerm = d
        permLauncher.launch(i)
        return d.await()
    }

    private suspend fun ensurePermissions(): Boolean {
        if (!engine.bind()) {
            log("اپ «OpenVPN for Android» نصب نیست یا در دسترس نیست.")
            return false
        }
        try {
            engine.api()?.prepare(packageName)?.let { if (!askPerm(it)) { log("دسترسی کنترل OpenVPN رد شد."); return false } }
            engine.api()?.prepareVPNService()?.let { if (!askPerm(it)) { log("دسترسی VPN رد شد."); return false } }
        } catch (e: Exception) {
            log("خطا در دریافت دسترسی: ${e.message}")
            return false
        }
        return true
    }

    private fun startTests() {
        if (running || files.isEmpty()) return
        results.clear()
        job = lifecycleScope.launch {
            running = true
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            try {
                statusText = "بررسی دسترسی‌ها..."
                if (!ensurePermissions()) { statusText = "متوقف شد"; return@launch }
                val total = files.size
                log("شروع تست $total فایل • ${duration} ثانیه")
                for ((idx, f) in files.toList().withIndex()) {
                    ensureActive()
                    progress = idx.toFloat() / total
                    statusText = "(${idx + 1}/$total) اتصال به ${f.name}"
                    log("→ ${f.name}")
                    val text = withContext(Dispatchers.IO) {
                        contentResolver.openInputStream(f.uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                    }
                    val r = if (text.isBlank()) TestResult(f.name, "خطا", error = "فایل خالی است")
                    else engine.testOne(f.name, text, user, pass, duration, this::log) { statusText = it }
                    results.add(r)
                    withContext(NonCancellable) { engine.disconnectAndWait() }
                }
                progress = 1f
                statusText = "پایان تست"
            } catch (e: CancellationException) {
                statusText = "متوقف شد"
                throw e
            } finally {
                withContext(NonCancellable) { engine.disconnectAndWait() }
                running = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun stopTests() { job?.cancel() }

    private fun openStore() {
        val pkg = "de.blinkt.openvpn"
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"))) }
        catch (_: ActivityNotFoundException) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")))
        }
    }

    // ---------------------------------------------------------------- رابط

    private val sortKeys = listOf("score" to "بهترین کیفیت", "ping" to "کمترین پینگ", "jitter" to "کمترین جیتر",
        "dl" to "بیشترین دانلود", "ul" to "بیشترین آپلود", "stab" to "بیشترین پایداری")

    @Composable
    private fun RgbBar() {
        val t = rememberInfiniteTransition(label = "rgb")
        val x by t.animateFloat(0f, 800f, infiniteRepeatable(tween(3500, easing = LinearEasing), RepeatMode.Restart), label = "x")
        Box(
            Modifier.fillMaxWidth().height(4.dp).background(
                Brush.linearGradient(listOf(CYAN, PURPLE, PINK, CYAN), start = Offset(x, 0f), end = Offset(x + 800f, 0f), tileMode = TileMode.Repeated)
            )
        )
    }

    @Composable
    private fun Panel(content: @Composable ColumnScope.() -> Unit) {
        Column(Modifier.fillMaxWidth().background(CARD, RoundedCornerShape(14.dp)).padding(12.dp), content = content)
    }

    @Composable
    private fun Screen() {
        var showPass by remember { mutableStateOf(false) }
        var sortKey by remember { mutableStateOf("score") }
        var onlyOk by remember { mutableStateOf(false) }
        var query by remember { mutableStateOf("") }

        val shown = results.filter { (!onlyOk || it.success) && it.fileName.contains(query, true) }.let { list ->
            fun low(v: Double?) = v ?: Double.MAX_VALUE
            fun high(v: Double?) = -(v ?: -1.0)
            when (sortKey) {
                "ping" -> list.sortedBy { low(it.pingMs) }
                "jitter" -> list.sortedBy { low(it.jitterMs) }
                "dl" -> list.sortedBy { high(it.dl) }
                "ul" -> list.sortedBy { high(it.ul) }
                "stab" -> list.sortedByDescending { it.stability }
                else -> list.sortedWith(compareByDescending<TestResult> { it.success }.thenByDescending { it.score })
            }
        }

        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            RgbBar()
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Spacer(Modifier.height(6.dp))
                    Text("OpenVPN RGB Tester", color = CYAN, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text("تست و رتبه‌بندی خودکار فایل‌های .ovpn", color = MUTED, fontSize = 12.sp)
                }
                item {
                    Panel {
                        Text("برای کار کردن، اپ رسمی «OpenVPN for Android» باید نصب باشد.", color = MUTED, fontSize = 12.sp)
                        TextButton(onClick = { openStore() }) { Text("نصب / باز کردن OpenVPN for Android", color = CYAN) }
                        OutlinedTextField(user, { user = it }, label = { Text("نام کاربری OpenVPN") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            pass, { pass = it }, label = { Text("رمز OpenVPN") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = { TextButton(onClick = { showPass = !showPass }) { Text(if (showPass) "پنهان" else "نمایش") } },
                        )
                    }
                }
                item {
                    Panel {
                        Text("فایل‌ها: ${files.size}", color = Color.White, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { pickFiles.launch(arrayOf("*/*")) }, enabled = !running) { Text("انتخاب فایل") }
                            OutlinedButton(onClick = { pickFolder.launch(null) }, enabled = !running) { Text("انتخاب پوشه") }
                            TextButton(onClick = { files.clear() }, enabled = !running) { Text("پاک کردن", color = PINK) }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("حالت تست", color = MUTED, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(5 to "آسان • ۵ث", 10 to "متوسط • ۱۰ث", 20 to "دقیق • ۲۰ث").forEach { (d, label) ->
                                FilterChip(selected = duration == d, onClick = { duration = d }, label = { Text(label) }, enabled = !running)
                            }
                        }
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(onClick = { startTests() }, enabled = !running && files.isNotEmpty(), modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = CYAN, contentColor = BG)) { Text("شروع تست") }
                        Button(onClick = { stopTests() }, enabled = running, modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = PINK, contentColor = BG)) { Text("توقف") }
                        OutlinedButton(onClick = { results.clear(); logLines.clear(); progress = 0f; statusText = "آماده" }, enabled = !running) { Text("ریست") }
                    }
                }
                item {
                    Panel {
                        Text(statusText, color = Color.White, fontSize = 13.sp)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(), color = PURPLE)
                    }
                }
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(sortKeys) { (k, label) -> FilterChip(selected = sortKey == k, onClick = { sortKey = k }, label = { Text(label) }) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = onlyOk, onCheckedChange = { onlyOk = it })
                        Spacer(Modifier.width(8.dp))
                        Text("فقط موفق‌ها", color = Color.White, fontSize = 13.sp)
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(onClick = { createCsv.launch("vpn-results.csv") }, enabled = results.isNotEmpty()) { Text("خروجی CSV") }
                    }
                    OutlinedTextField(query, { query = it }, label = { Text("جستجوی نام فایل") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                items(shown) { r -> ResultCard(r) }
                item {
                    if (logLines.isNotEmpty()) Panel {
                        Text("گزارش", color = MUTED, fontSize = 12.sp)
                        logLines.takeLast(25).forEach { Text(it, color = Color(0xFFB8C0DC), fontSize = 11.sp) }
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    private fun f1(v: Double?) = if (v == null) "—" else String.format(Locale.US, "%.1f", v)

    @Composable
    private fun ResultCard(r: TestResult) {
        val c = if (r.score >= 75) CYAN else if (r.score >= 50) PURPLE else MUTED
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.fileName, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text(r.status + if (r.error.isNotBlank()) " • ${r.error}" else "", color = if (r.success) CYAN else PINK, fontSize = 11.sp)
                }
                Text(f1(r.score), color = c, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            }
            if (r.ip.isNotBlank())
                Text("${r.ip}  ${listOf(r.country, r.city).filter { it.isNotBlank() }.joinToString(" / ")}", color = MUTED, fontSize = 12.sp)
            if (r.success || r.pingMs != null) {
                Spacer(Modifier.height(4.dp))
                Text("Ping ${f1(r.pingMs)} ms  •  Jitter ${f1(r.jitterMs)} ms", color = Color.White, fontSize = 12.sp)
                Text("↓ ${f1(r.dl)} Mbps  •  ↑ ${f1(r.ul)} Mbps  •  پایداری ${f1(r.stability)}%", color = Color.White, fontSize = 12.sp)
            }
        }
    }
}
