package com.asoluya.fanqieup

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

private val Bg = Color(0xFFFFF7F2)
private val Card = Color.White
private val Ink = Color(0xFF26201C)
private val Muted = Color(0xFF8A7F76)
private val Accent = Color(0xFFFF5A2D)
private val Line = Color(0xFFF0E2D8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { App() }
    }
}

private class PrefsProgress(context: Context) : UploadEngine.Progress {
    private val prefs = context.getSharedPreferences("fanqie_up", Context.MODE_PRIVATE)
    override fun lastUploaded(): Int = prefs.getInt("last_uploaded", 0)
    override fun markSuccess(index: Int) {
        if (index > lastUploaded()) prefs.edit().putInt("last_uploaded", index).apply()
    }
    override fun dailyRemaining(dateKey: String, limit: Int): Int =
        prefs.getInt("remain_$dateKey", limit).coerceIn(0, limit)
    override fun consumeDaily(dateKey: String, chars: Int, limit: Int) {
        val left = (dailyRemaining(dateKey, limit) - chars).coerceAtLeast(0)
        prefs.edit().putInt("remain_$dateKey", left).apply()
    }
    fun resetProgress() = prefs.edit().remove("last_uploaded").apply()
}

@SuppressLint("SetJavaScriptEnabled")
private fun makeWebView(context: Context): WebView {
    val web = WebView(context)
    web.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        // 桌面 UA + 宽视口：作家后台是桌面站（同上游 Edge 桌面浏览器原理）
        userAgentString =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
    }
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
    web.webViewClient = WebViewClient()
    web.webChromeClient = WebChromeClient()
    web.loadUrl("https://fanqienovel.com/main/writer/book-manage")
    return web
}

@Composable
private fun App() {
    val context = LocalContext.current
    val webView = remember { makeWebView(context) }
    val progress = remember { PrefsProgress(context) }
    var tab by remember { mutableStateOf(0) }
    var chapters by remember { mutableStateOf<List<Chapter>>(emptyList()) }
    var fileLabel by remember { mutableStateOf("未选择 txt（可多选，整本或一章一文件）") }
    var bookName by remember { mutableStateOf("") }
    var publishUrl by remember { mutableStateOf("") }
    var startIndex by remember { mutableStateOf("1") }
    var minDelay by remember { mutableStateOf("15") }
    var maxDelay by remember { mutableStateOf("35") }
    var dryRun by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var engine by remember { mutableStateOf<UploadEngine?>(null) }
    val logs = remember { mutableStateListOf<String>() }
    val status = remember { mutableStateMapOf<Int, String>() }

    fun log(msg: String) {
        logs.add(msg)
        if (logs.size > 300) logs.removeAt(0)
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        Thread {
            val files = uris.map { uri ->
                val name = queryName(context, uri)
                val bytes = context.contentResolver.openInputStream(uri)?.readBytes()
                    ?: ByteArray(0)
                name to decodeText(bytes)
            }
            val parsed = parseFiles(files)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                chapters = parsed
                status.clear()
                fileLabel = "${files.size} 个文件 · 解析 ${parsed.size} 章 · " +
                    "共 ${parsed.sumOf { it.charCount }} 字"
                log("已解析 ${parsed.size} 章。")
            }
        }.start()
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
        // 作家后台 WebView 常驻（登录态持久），上传页盖在上面
        AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())
        if (tab == 0) {
            Column(
                Modifier.fillMaxSize().background(Bg)
                    .verticalScroll(rememberScrollState()).padding(16.dp)
            ) {
                Text("番茄上传助手", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Ink)
                Text(
                    "登录作家后台 → 选书 → 批量上传 txt 章节（顺序低速、断点续传）",
                    fontSize = 13.sp, color = Muted,
                )
                Spacer(Modifier.height(14.dp))
                Section("1 · 登录与选书") {
                    Text(
                        "先切到下方「作家后台」登录，打开目标书（或直接填发布页链接）。" +
                            "登录态会保存，下次免登。",
                        fontSize = 13.sp, color = Muted,
                    )
                    Spacer(Modifier.height(8.dp))
                    Field("书名（在作品管理页按书名点进）", bookName) { bookName = it }
                    Spacer(Modifier.height(8.dp))
                    Field("发布页链接（可选，填了直达创建章节页）", publishUrl) { publishUrl = it }
                }
                Section("2 · 章节文件") {
                    Text(fileLabel, fontSize = 13.sp, color = Muted)
                    Spacer(Modifier.height(8.dp))
                    Btn("选择 txt 文件（可多选）", accent = false) {
                        picker.launch(arrayOf("text/plain", "text/*", "*/*"))
                    }
                    if (chapters.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        LazyColumn(Modifier.fillMaxWidth().height(220.dp)) {
                            items(chapters) { ch ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${ch.index}. ${ch.title}",
                                        fontSize = 13.sp, color = Ink,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text("${ch.charCount}字", fontSize = 12.sp, color = Muted)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        status[ch.index] ?: "待传",
                                        fontSize = 12.sp,
                                        color = when (status[ch.index]) {
                                            "成功", "已定时" -> Color(0xFF2E9E5B)
                                            "失败" -> Color(0xFFD33A2C)
                                            "上传中" -> Accent
                                            else -> Muted
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                Section("3 · 上传设置") {
                    Row {
                        Box(Modifier.weight(1f)) {
                            Field("起始章（顺序号）", startIndex) { startIndex = it }
                        }
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.weight(1f)) {
                            Field("章间隔最小秒", minDelay) { minDelay = it }
                        }
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.weight(1f)) {
                            Field("章间隔最大秒", maxDelay) { maxDelay = it }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CheckBox(dryRun) { dryRun = it }
                        Spacer(Modifier.width(8.dp))
                        Text("试填不发布（dry-run）", fontSize = 14.sp, color = Ink)
                        Spacer(Modifier.width(16.dp))
                        Text(
                            "重置进度（已传到第 ${progress.lastUploaded()} 章）",
                            fontSize = 13.sp, color = Accent,
                            modifier = Modifier.clickable {
                                progress.resetProgress(); log("进度已重置。")
                            },
                        )
                    }
                    Text(
                        "日限默认 5 万字，超出自动转次日定时；发布设置自动选「是否使用AI=否」。",
                        fontSize = 12.sp, color = Muted,
                    )
                }
                Row {
                    Box(Modifier.weight(1f)) {
                        Btn(if (running) "上传中…" else "开始上传", accent = true) {
                            if (running) return@Btn
                            if (chapters.isEmpty()) { log("先选 txt 文件。"); return@Btn }
                            val eng = UploadEngine(
                                webView,
                                log = { msg ->
                                    android.os.Handler(android.os.Looper.getMainLooper())
                                        .post { log(msg) }
                                },
                                onChapter = { idx, st ->
                                    android.os.Handler(android.os.Looper.getMainLooper())
                                        .post { status[idx] = st }
                                },
                            )
                            engine = eng
                            running = true
                            tab = 1 // 切到后台页看自动化过程/随时登录
                            val cfg = UploadEngine.Config(
                                bookName = bookName.trim(),
                                publishUrl = publishUrl.trim(),
                                startIndex = startIndex.toIntOrNull() ?: 1,
                                minDelaySec = minDelay.toDoubleOrNull() ?: 15.0,
                                maxDelaySec = maxDelay.toDoubleOrNull() ?: 35.0,
                                dryRun = dryRun,
                            )
                            Thread {
                                try {
                                    eng.run(chapters, cfg, progress)
                                } catch (e: Exception) {
                                    android.os.Handler(android.os.Looper.getMainLooper())
                                        .post { log("结束：${e.message}") }
                                } finally {
                                    android.os.Handler(android.os.Looper.getMainLooper())
                                        .post { running = false }
                                }
                            }.start()
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.weight(1f)) {
                        Btn("停止", accent = false) { engine?.stopped = true }
                    }
                }
                Section("日志") {
                    if (logs.isEmpty()) {
                        Text("暂无日志", fontSize = 13.sp, color = Muted)
                    } else {
                        logs.takeLast(60).forEach {
                            Text(it, fontSize = 12.sp, color = Ink)
                        }
                    }
                }
                Spacer(Modifier.height(76.dp))
            }
        }
        // 底栏
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Card).border(1.dp, Line).padding(10.dp)
        ) {
            TabBtn("上传", tab == 0, Modifier.weight(1f)) { tab = 0 }
            TabBtn("作家后台", tab == 1, Modifier.weight(1f)) { tab = 1 }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 12.dp)
            .clip(RoundedCornerShape(16.dp)).background(Card)
            .border(1.dp, Line, RoundedCornerShape(16.dp)).padding(14.dp)
    ) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
        Spacer(Modifier.height(8.dp))
        content()
    }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) {
    Column {
        Text(label, fontSize = 12.sp, color = Muted)
        Spacer(Modifier.height(4.dp))
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(Bg).border(1.dp, Line, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 10.dp)
        ) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                textStyle = TextStyle(fontSize = 14.sp, color = Ink),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun Btn(text: String, accent: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (accent) Accent else Card)
            .border(1.dp, if (accent) Accent else Line, RoundedCornerShape(12.dp))
            .clickable { onClick() }.padding(vertical = 13.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, fontSize = 15.sp, fontWeight = FontWeight.Bold,
            color = if (accent) Color.White else Ink,
        )
    }
}

@Composable
private fun TabBtn(text: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(12.dp))
            .background(if (selected) Accent else Color.Transparent)
            .clickable { onClick() }.padding(vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, fontSize = 15.sp, fontWeight = FontWeight.Bold,
            color = if (selected) Color.White else Muted,
        )
    }
}

@Composable
private fun CheckBox(checked: Boolean, onChange: (Boolean) -> Unit) {
    Box(
        Modifier.width(24.dp).height(24.dp).clip(RoundedCornerShape(6.dp))
            .background(if (checked) Accent else Card)
            .border(1.dp, if (checked) Accent else Line, RoundedCornerShape(6.dp))
            .clickable { onChange(!checked) },
        contentAlignment = Alignment.Center,
    ) {
        if (checked) Text("✓", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

private fun queryName(context: Context, uri: Uri): String {
    var name = "章节.txt"
    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (i >= 0 && c.moveToFirst()) name = c.getString(i) ?: name
    }
    return name
}

private fun decodeText(bytes: ByteArray): String {
    for (cs in listOf(Charsets.UTF_8, charset("GB18030"))) {
        try {
            val s = String(bytes, cs)
            if (!s.contains('\uFFFD')) return s.removePrefix("\uFEFF")
        } catch (_: Exception) {
        }
    }
    return String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
}
