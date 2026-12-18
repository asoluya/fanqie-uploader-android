package com.asoluya.fanqieup

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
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

private const val WRITER_URL = "https://fanqienovel.com/main/writer/book-manage"
private const val WRITER_HOME_URL = "https://fanqienovel.com/main/writer"

// 作家后台是桌面站：桌面 UA（纯 Chrome，不带 Edg/wv 标记，免得被站点按
// 嵌入式 WebView 降级渲染）。页面自带 viewport 是 width=device-width +
// maximum-scale=1 + user-scalable=0，手机窄视口下桌面布局挤成一列、
// 主体空白且禁缩放——加载后把 viewport 撑到 1280 宽视口整页缩放显示
// （同 Ruda 发布页电脑模式），可双指放大点登录表单。
private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

// 1280 宽视口只给作家后台桌面布局用。登录弹窗在宽视口下被整页缩放，
// 点按落点与视觉位置对不齐、「获取验证码」看着在那儿却点不中；弹窗出现时
// 切回手机视口原生大小，弹窗关闭再恢复 1280。顺带唤醒手机号输入框的
// React 校验状态（自动填充只填 DOM 值不触发 onChange 时，获取验证码按钮
// 会一直是灰色禁用态，怎么点都没反应），并给按钮链路补 pointer-events。
private const val DESKTOP_VIEWPORT_JS =
    "(function(){try{" +
    "function setVp(c){var m=document.querySelector('meta[name=viewport]');" +
    "if(!m){m=document.createElement('meta');m.name='viewport';" +
    "(document.head||document.documentElement).appendChild(m);}" +
    "if(m.getAttribute('content')!==c)m.setAttribute('content',c);}" +
    "function wake(){var ins=document.querySelectorAll('input');" +
    "for(var i=0;i<ins.length;i++){var el=ins[i];var v=(el.value||'').replace(/\\s/g,'');" +
    "if(/^1\\d{10}$/.test(v)&&el.dataset.fqWoke!==v){el.dataset.fqWoke=v;" +
    "try{var st=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;" +
    "st.call(el,v);}catch(e){}" +
    "el.dispatchEvent(new Event('input',{bubbles:true}));" +
    "el.dispatchEvent(new Event('change',{bubbles:true}));" +
    "el.dispatchEvent(new KeyboardEvent('keyup',{bubbles:true}));}}}" +
    "function fixBtn(){var els=document.querySelectorAll('button,span,div,a');" +
    "for(var i=0;i<els.length;i++){var t=(els[i].textContent||'').trim();" +
    "if(t==='获取验证码'||t==='重新获取'){var n=els[i];" +
    "for(var d=0;d<4&&n;d++){n.style.pointerEvents='auto';n=n.parentElement;}" +
    "els[i].style.cursor='pointer';}}}" +
    "function apply(){var txt=document.body?document.body.innerText:'';" +
    "var login=txt.indexOf('验证码登录')>=0||txt.indexOf('获取验证码')>=0;" +
    "if(login){setVp('width=device-width,initial-scale=1,maximum-scale=5,user-scalable=yes');" +
    "wake();fixBtn();}" +
    "else{setVp('width=1280,maximum-scale=5,user-scalable=yes');}}" +
    "apply();" +
    "if(!window.__fqVpFix){window.__fqVpFix=1;var timer=null;" +
    "var ob=new MutationObserver(function(){clearTimeout(timer);" +
    "timer=setTimeout(apply,300);});" +
    "if(document.body)ob.observe(document.body,{childList:true,subtree:true});" +
    "setInterval(apply,1500);}" +
    "}catch(e){}})();"

@SuppressLint("SetJavaScriptEnabled")
private fun WebSettings.applyWriterSettings() {
    javaScriptEnabled = true
    domStorageEnabled = true
    databaseEnabled = true
    userAgentString = DESKTOP_UA
    useWideViewPort = true
    loadWithOverviewMode = true
    setSupportZoom(true)
    builtInZoomControls = true
    displayZoomControls = false
    // 登录走 SSO 弹窗/新窗口：不开这两项，window.open 被直接吞掉，
    // 页面只剩空白主体（首版登录页空白的根因之一）。
    javaScriptCanOpenWindowsAutomatically = true
    setSupportMultipleWindows(true)
    mediaPlaybackRequiresUserGesture = false
    allowContentAccess = true
    loadsImagesAutomatically = true
    // 登录 iframe/验证码等第三方资源有 http 混排时别整块拦掉
    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
    cacheMode = WebSettings.LOAD_DEFAULT
    textZoom = 100
}

/**
 * 当前弹窗层（window.open 的子 WebView）。选书/新建章节这类同站链接也走
 * window.open，弹窗若没加载完就一直以空白层盖住主页面（选书后全白、
 * 点刷新也没用，因为刷新的是底下主页面），所以弹窗必须可被 UI 主动关掉，
 * 同站地址更要在加载开始就转回主 WebView，根本不让它盖层。
 */
private class PopupHolder {
    var popup: WebView? = null
    fun close() {
        val p = popup ?: return
        popup = null
        (p.parent as? ViewGroup)?.removeView(p)
        p.destroy()
    }
}

private fun isFanqieUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val host = try { Uri.parse(url).host?.lowercase() } catch (_: Exception) { null }
    return host == "fanqienovel.com" || host?.endsWith(".fanqienovel.com") == true
}

@SuppressLint("SetJavaScriptEnabled")
private fun makeWebView(context: Context, popupHolder: PopupHolder): WebView {
    val web = WebView(context)
    web.layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )
    web.settings.applyWriterSettings()
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
    // 白屏自恢复只对同一地址试一次，免得真故障时无限刷新
    val recoveredUrls = mutableSetOf<String>()
    web.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val scheme = request.url.scheme?.lowercase()
            // http/https 留在 WebView 内；intent/snssdk 等拉起外部 App 的
            // scheme 直接吞掉，避免 ERR_UNKNOWN_URL_SCHEME 整页变空白。
            return scheme != "http" && scheme != "https"
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            view.evaluateJavascript(DESKTOP_VIEWPORT_JS, null)
            // SPA 渲染后可能重置 viewport，延迟补一次
            view.postDelayed(
                { view.evaluateJavascript(DESKTOP_VIEWPORT_JS, null) }, 800,
            )
            CookieManager.getInstance().flush()
            // 选书跳章节管理页后整页全白：SPA 分包没拉下来/渲染没起来时
            // body 是空的。等 2.5 秒还几乎没文字就自动重载一次（同地址只
            // 试一次），不用用户对着白页点刷新猜。
            if (isFanqieUrl(url) && !url.isNullOrBlank()) {
                val target = url
                Handler(Looper.getMainLooper()).postDelayed({
                    if (view.url != target) return@postDelayed
                    view.evaluateJavascript(
                        "(function(){return document.body?" +
                            "(document.body.innerText||'').trim().length:0})()",
                    ) { value ->
                        val len = value?.trim()?.toIntOrNull() ?: 0
                        if (len < 10 && recoveredUrls.add(target)) {
                            view.reload()
                        }
                    }
                }, 2500)
            }
        }

        override fun doUpdateVisitedHistory(
            view: WebView,
            url: String?,
            isReload: Boolean,
        ) {
            super.doUpdateVisitedHistory(view, url, isReload)
            // SPA 内部路由（选书进章节管理）不走 onPageFinished，补注入
            // viewport；脚本只在 content 不同时才改，不会点按中途重排版。
            Handler(Looper.getMainLooper()).postDelayed(
                { view.evaluateJavascript(DESKTOP_VIEWPORT_JS, null) }, 300,
            )
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            super.onReceivedError(view, request, error)
            // 主框架加载失败会直接白屏：同地址自动重试一次
            val url = request.url?.toString()
            if (request.isForMainFrame && isFanqieUrl(url) &&
                !url.isNullOrBlank() && recoveredUrls.add("err:$url")
            ) {
                Handler(Looper.getMainLooper()).postDelayed(
                    { if (view.url == url) view.reload() }, 1200,
                )
            }
        }
    }
    web.webChromeClient = object : WebChromeClient() {
        // 登录弹窗（window.open）：子 WebView 接住目标地址后转回主
        // WebView 打开，登录流程不丢、登录态落在同一个 Cookie 罐里。
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: android.os.Message?,
        ): Boolean {
            val transport = resultMsg?.obj as? WebView.WebViewTransport
                ?: return false
            val popup = WebView(view.context)
            popup.settings.applyWriterSettings()
            CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)
            popup.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // 新弹窗顶掉旧弹窗，免得空白层越叠越多
            popupHolder.close()
            popupHolder.popup = popup
            fun closePopup() {
                if (popupHolder.popup === popup) {
                    popupHolder.close()
                } else {
                    (popup.parent as? ViewGroup)?.removeView(popup)
                    popup.destroy()
                }
            }
            // 弹窗 6 秒还停在空白页（about:blank/没地址）就撤掉盖层，
            // 别让它把主页面一直盖成全白
            Handler(Looper.getMainLooper()).postDelayed({
                val u = popup.url
                if (popupHolder.popup === popup &&
                    (u.isNullOrBlank() || u == "about:blank")
                ) {
                    closePopup()
                }
            }, 6000)
            popup.webChromeClient = object : WebChromeClient() {
                override fun onCloseWindow(window: WebView?) {
                    closePopup()
                }
            }
            popup.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    popupView: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val scheme = request.url.scheme?.lowercase()
                    if (scheme != "http" && scheme != "https") return true
                    // 同站跳转（选书进章节管理、登录成功回后台）直接转回
                    // 主 WebView，不让弹窗层盖住主页面变全白；只有第三方
                    // 登录/验证码弹窗才真显示在上层。
                    if (isFanqieUrl(request.url.toString())) {
                        web.loadUrl(request.url.toString())
                        closePopup()
                        return true
                    }
                    return false
                }

                override fun onPageStarted(
                    popupView: WebView,
                    url: String?,
                    favicon: Bitmap?,
                ) {
                    super.onPageStarted(popupView, url, favicon)
                    // window.open 的首个地址不走 shouldOverrideUrlLoading，
                    // 在加载开始就拦：同站转回主页面并撤盖层，不等
                    // onPageFinished（SPA 长连接下它可能迟迟不来，
                    // 弹窗就一直空白盖着——选书后全白的根因）。
                    if (isFanqieUrl(url) && !url.isNullOrBlank()) {
                        web.loadUrl(url)
                        closePopup()
                    }
                }

                override fun onPageFinished(popupView: WebView, url: String?) {
                    super.onPageFinished(popupView, url)
                    popupView.evaluateJavascript(DESKTOP_VIEWPORT_JS, null)
                    if (isFanqieUrl(url) && !url.isNullOrBlank()) {
                        web.loadUrl(url)
                        closePopup()
                    }
                }
            }
            // 弹窗真显示在主 WebView 上层（验证码/登录弹窗点得中），
            // 不再把地址转回主页面导致弹窗内容被吞、按钮点了没反应。
            (web.parent as? ViewGroup)?.addView(popup)
            transport.webView = popup
            resultMsg.sendToTarget()
            return true
        }
    }
    web.isFocusable = true
    web.isFocusableInTouchMode = true
    web.setOnTouchListener { v, _ ->
        if (!v.hasFocus()) v.requestFocus()
        false
    }
    // 等挂到窗口并完成布局再加载：创建时宽高为 0 就 loadUrl，
    // overview 缩放按 0 宽算，首屏会缩成一条/空白。
    web.post { if (web.url.isNullOrBlank()) web.loadUrl(WRITER_URL) }
    return web
}

@Composable
private fun App() {
    val context = LocalContext.current
    val popupHolder = remember { PopupHolder() }
    val webView = remember { makeWebView(context, popupHolder) }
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
        if (tab == 1) {
            // 后台页空白/卡住时自救：刷新当前页，或回作家专区入口重进登录
            Row(
                Modifier.align(Alignment.TopEnd).padding(top = 36.dp, end = 12.dp)
            ) {
                MiniBtn("关弹窗") { popupHolder.close() }
                Spacer(Modifier.width(8.dp))
                MiniBtn("刷新") { popupHolder.close(); webView.reload() }
                Spacer(Modifier.width(8.dp))
                MiniBtn("作家专区") {
                    popupHolder.close(); webView.loadUrl(WRITER_HOME_URL)
                }
            }
        }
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
private fun MiniBtn(text: String, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(999.dp))
            .background(Accent)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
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
