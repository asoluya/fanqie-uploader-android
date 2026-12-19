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
import androidx.compose.runtime.LaunchedEffect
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
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLDecoder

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
    fun resetProgress() = prefs.edit().remove("last_uploaded").apply()
    fun savedBookName(): String = prefs.getString("book_name", "") ?: ""
    fun savedPublishUrl(): String = prefs.getString("publish_url", "") ?: ""
    fun saveBook(name: String, url: String) =
        prefs.edit().putString("book_name", name).putString("publish_url", url).apply()
}

private const val WRITER_URL = "https://fanqienovel.com/main/writer/book-manage"
private const val WRITER_HOME_URL = "https://fanqienovel.com/main/writer"

/** 从作家后台作品列表读到的一本书：书名 + 发布页链接（/main/writer/{bookId}/publish）。 */
private data class BookOption(val name: String, val url: String, val bookId: String)

// 卡片按钮/页签文案，不是书名（曾把「作品相关」读成书名）。
private val GENERIC_BOOK_NAMES = setOf(
    "作品相关", "章节相关", "本书相关", "书籍相关", "相关作品",
    "作品管理", "章节管理", "作品信息", "作品详情", "章节详情",
)

/**
 * 章节管理链接 /main/writer/chapter-manage/{bookId}&{URL编码书名}?type=1
 * 的编码段解出来就是真书名；抓取 JS 已解，这里再兜一层，
 * 旧版存错的「作品相关」+ 编码链接打开新版即自动纠正。
 */
private fun decodeBookNameFromUrl(url: String): String {
    val seg = Regex("""/\d{10,}&([^/?#]+)""").find(url)?.groupValues?.get(1)
        ?: Regex("""[?&](?:book_name|bookName|novel_name|novelName)=([^&#]+)""")
            .find(url)?.groupValues?.get(1)
        ?: return ""
    var v = seg
    repeat(2) {
        val d = try { URLDecoder.decode(v, "UTF-8") } catch (_: Exception) { v }
        if (d == v) return@repeat
        v = d
    }
    return v.trim().takeIf { it.length in 2..60 && it !in GENERIC_BOOK_NAMES } ?: ""
}

private fun fixBookOption(b: BookOption): BookOption {
    val decoded = decodeBookNameFromUrl(b.url)
    val name = when {
        decoded.isNotBlank() -> decoded
        b.name.trim() in GENERIC_BOOK_NAMES -> ""
        else -> b.name.trim()
    }
    val id = b.bookId.ifBlank {
        Regex("""(?:chapter-manage|book-manage|manage|publish)/(\d{10,})""")
            .find(b.url)?.groupValues?.get(1)
            ?: Regex("""/(\d{10,})(?:&|/|$|\?)""").find(b.url)?.groupValues?.get(1)
            ?: ""
    }
    val url = if (id.isNotBlank() &&
        (b.url.contains("chapter-manage") || b.url.contains("/manage"))
    ) {
        "https://fanqienovel.com/main/writer/$id/publish"
    } else {
        b.url.trim()
    }
    return BookOption(name, url, id)
}

// 作品列表抓取：后台是 React SPA，书卡未必是 <a href>，所以多路并行——
// ① 真链接（publish/manage/chapter）配卡片标题；② 卡片动作按钮
// （章节管理/新建章节/继续创作）反推卡片书名；③ 页面 HTML 里内嵌的
// book_name/book_id JSON；④ React props/fiber 里的数据对象；⑤ 当前
// 地址本身带 bookId（已在某本书的管理/发布页）。拿到 bookId 就拼
// 发布页链接 /main/writer/{id}/publish，manage 链接也转成 publish。
private const val READ_BOOKS_JS = """
(function(){try{
var out=[],byKey={},byName={};
function clean(t){return (t||'').replace(/\s+/g,' ').trim();}
function decSeg(s){var v=s||'';
  for(var i=0;i<2;i++){try{var d=decodeURIComponent(v.replace(/\+/g,' '));
    if(d===v)break;v=d;}catch(e){break;}}
  return clean(v);}
// 章节管理链接形如 /main/writer/chapter-manage/{bookId}&{URL编码书名}?type=1，
// 编码段解出来就是真书名（如「掌门别闭关，先还我三百万」），比卡片上
// 抓到的按钮文案（「作品相关」之类）可靠得多，拿到就以它为准。
function nameFromUrl(url){if(!url)return '';
  var m=url.match(/\/\d{10,}&([^/?#]+)/);
  if(m){var n=decSeg(m[1]);if(n&&!badName(n))return n;}
  var q=url.match(/[?&](?:book_name|bookName|novel_name|novelName)=([^&#]+)/);
  if(q){var n2=decSeg(q[1]);if(n2&&!badName(n2))return n2;}
  return '';}
function idFromUrl(url){if(!url)return '';
  var m=url.match(/(?:chapter-manage|book-manage|manage|publish)\/(\d{10,})/)||
    url.match(/\/writer\/(\d{10,})(?:&|\/|$|\?)/)||
    url.match(/\/(\d{10,})(?:&|\/|$|\?)/)||
    url.match(/[?&](?:book_id|bookId)=(\d{10,})/);
  return m?m[1]:'';}
function add(name,url,id){
  name=clean(name);url=clean(url);id=clean(id);
  var urlName=nameFromUrl(url);
  if(urlName)name=urlName;
  else if(badName(name))name='';
  if(!id&&url)id=idFromUrl(url);
  if(url&&url.indexOf('http')!==0){try{url=new URL(url,location.href).href;}catch(e){}}
  if(id&&(/chapter-manage/.test(url)||/\/manage(\/|$|\?)/.test(url)))
    url='https://fanqienovel.com/main/writer/'+id+'/publish';
  if(!url&&id)url='https://fanqienovel.com/main/writer/'+id+'/publish';
  if(!name&&!id)return;
  if(name&&byName[name]){var e0=byName[name];
    if(!e0.bookId&&id){e0.bookId=id;byKey[id]=e0;}
    if((!e0.url||/manage/.test(e0.url))&&url)e0.url=url;return;}
  var key=id||name||url;
  if(byKey[key]){var e1=byKey[key];
    if(name&&(!e1.name||badName(e1.name)||urlName)){
      if(e1.name&&byName[e1.name]===e1)delete byName[e1.name];
      e1.name=name;byName[name]=e1;}
    if((!e1.url||/manage/.test(e1.url))&&url)e1.url=url;return;}
  var o={name:name,url:url,bookId:id};byKey[key]=o;
  if(name)byName[name]=o;out.push(o);
}
var BAD=['作品管理','章节管理','新建章节','创建章节','继续创作','编辑作品','编辑',
'删除','数据','收益','评论','设置','作家专区','作家后台','创建作品','新建作品',
'全部作品','连载中','已完结','审核中','草稿箱','草稿','发布','下一步','登录',
'验证码登录','扫码登录','首页','消息','通知','帮助','退出登录','短故事','小说',
'作品','管理','查看','详情','更多','作品信息','签约','未签约','已签约',
'作品相关','章节相关','本书相关','书籍相关','相关作品','作品详情','章节详情',
'作品设置','章节设置','作品数据','章节列表','作品列表','全部章节','已发布',
'待发布','审核失败','定时发布','存稿箱','回收站'];
function badName(t){t=clean(t);if(!t||t.length<2||t.length>60)return true;
  for(var i=0;i<BAD.length;i++)if(t===BAD[i])return true;
  if(/^(作品|章节|本书|书籍|小说)(相关|信息|详情|管理|设置|数据|列表)?$/.test(t))return true;
  if(/^\d+$/.test(t))return true;
  if(/最新章节|更新于|累计|阅读量|收藏量|字数|章节数/.test(t))return true;
  return false;}
function titleFromCard(el){var n=el;
  for(var d=0;d<7&&n;d++){
    var txt=clean(n.innerText||'');
    if(txt.length>700)break;
    var acts=(txt.match(/章节管理|新建章节|继续创作/g)||[]).length;
    if(acts>1)break;
    if(n.querySelectorAll){
      var cands=n.querySelectorAll('[class*=title],[class*=Title],[class*=name],[class*=Name],h1,h2,h3,h4,strong,b,a,span,div');
      var best='',bestScore=-1;
      for(var i=0;i<cands.length;i++){var c=cands[i];
        if(c.childElementCount>1)continue;
        var t=clean(c.innerText||c.textContent||'');
        if(badName(t))continue;
        var score=0;var cls=(c.className||'')+'';
        // 书名在卡片标题处抓；「作品相关」这类按钮/页签文案已在 badName
        // 拦掉，按钮/页签类元素再降权，免得抢过真标题。
        if(/book[-_]?(title|name)|title|name/i.test(cls))score+=6;
        if(/tab|btn|button|action|menu|nav|tag|label|status|operate/i.test(cls))score-=6;
        if(c.tagName==='BUTTON')score-=6;
        if(/^H[1-4]$/.test(c.tagName))score+=4;
        if(c.tagName==='STRONG'||c.tagName==='B')score+=2;
        if(t.length>=4&&t.length<=40)score+=2;
        score+=Math.min(t.length,20)/10;
        if(score>bestScore){bestScore=score;best=t;}}
      if(best)return best;}
    n=n.parentElement;}
  return '';}
// ① 真链接
var links=document.querySelectorAll('a[href]');
for(var i=0;i<links.length;i++){var href=links[i].href||'';
  if(href.indexOf('/main/writer/')<0)continue;
  if(/book-manage|\/create(\/|$|\?)/.test(href))continue;
  if(!/publish|manage|chapter|book/.test(href))continue;
  var lt=clean(links[i].innerText||'');
  add(badName(lt)?titleFromCard(links[i]):lt,href,'');}
// ② 卡片动作按钮反推书名
var els=document.querySelectorAll('button,a,span,div');
for(var j=0;j<els.length;j++){var t2=clean(els[j].innerText||'');
  if(t2==='章节管理'||t2==='新建章节'||t2==='创建章节'||t2==='继续创作'){
    var nm=titleFromCard(els[j]);if(nm)add(nm,'','');}}
// ③ 内嵌 JSON 里的 book_name/book_id
try{var html=document.documentElement.innerHTML.slice(0,3000000);
  function dec(v){try{return JSON.parse('"'+v.replace(/"/g,'\\"')+'"');}catch(e){return v;}}
  var re1=/"(?:book_name|bookName|novel_name|novelName)"\s*:\s*"([^"]{2,60})"[\s\S]{0,500}?"(?:book_id|bookId)"\s*:\s*"?(\d{10,})"?/g;
  var re2=/"(?:book_id|bookId)"\s*:\s*"?(\d{10,})"?[\s\S]{0,500}?"(?:book_name|bookName|novel_name|novelName)"\s*:\s*"([^"]{2,60})"/g;
  var mm;while((mm=re1.exec(html))!==null)add(dec(mm[1]),'',mm[2]);
  while((mm=re2.exec(html))!==null)add(dec(mm[2]),'',mm[1]);
}catch(e){}
// ④ React props/fiber 数据对象
try{var seen=new WeakSet();var budget=30000;
  function scan(o,depth){if(!o||typeof o!=='object'||depth>6||budget--<=0)return;
    if(seen.has(o))return;seen.add(o);
    if(o instanceof Node)return;
    var nm=o.book_name||o.bookName||o.novel_name||o.novelName||'';
    var id=o.book_id||o.bookId||'';
    if(nm&&id&&/^\d{10,}$/.test(id+'')&&!badName(nm+''))add(nm+'','',id+'');
    if(Array.isArray(o)){for(var k=0;k<o.length&&k<60;k++)scan(o[k],depth+1);return;}
    for(var key in o){if(key==='children'||key==='return'||key==='sibling'||
      key==='stateNode'||key==='alternate')continue;
      try{scan(o[key],depth+1);}catch(e){}}}
  var all=document.querySelectorAll('*');
  for(var q=0;q<all.length&&q<5000&&budget>0;q++){
    var node=all[q];var keys=Object.keys(node);
    for(var w=0;w<keys.length;w++){
      if(keys[w].indexOf('__reactProps')===0||keys[w].indexOf('__reactFiber')===0||
         keys[w].indexOf('__reactInternalInstance')===0){
        try{scan(node[keys[w]],0);}catch(e){}}}}
}catch(e){}
// ⑤ 当前地址带 bookId（chapter-manage/{id}&{编码书名} 也认）
var curId=idFromUrl(location.href);
if(curId&&/chapter-manage|manage|publish/.test(location.href)){
  var dt=clean(document.title||'').replace(/[-_|].*$/,'');
  add(nameFromUrl(location.href)||(badName(dt)?'':dt),location.href,curId);}
out.sort(function(a,b){
  return ((b.name?1:0)+(b.bookId?1:0))-((a.name?1:0)+(a.bookId?1:0));});
var body=document.body?document.body.innerText:'';
return JSON.stringify({url:location.href,
  login:/验证码登录|扫码登录|获取验证码/.test(body),
  books:out.slice(0,30)});
}catch(e){return JSON.stringify({error:String(e),books:[]});}})();
"""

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
    var selected by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var startChapter by remember { mutableStateOf(1) }
    var fileLabel by remember { mutableStateOf("未选择 txt（可多选，整本或一章一文件）") }
    // 旧版可能存了错书名（「作品相关」）+ 编码链接，打开即按链接解码纠正
    val savedBook = remember {
        fixBookOption(BookOption(progress.savedBookName(), progress.savedPublishUrl(), ""))
    }
    var bookName by remember { mutableStateOf(savedBook.name) }
    var publishUrl by remember { mutableStateOf(savedBook.url) }
    var books by remember { mutableStateOf<List<BookOption>>(emptyList()) }
    var readingBooks by remember { mutableStateOf(false) }
    var bookReadMsg by remember { mutableStateOf("") }
    var autoReadTried by remember { mutableStateOf(false) }
    var startIndex by remember { mutableStateOf("1") }
    var minDelay by remember { mutableStateOf("15") }
    var maxDelay by remember { mutableStateOf("35") }
    var dryRun by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var progressTick by remember { mutableStateOf(0) }
    var engine by remember { mutableStateOf<UploadEngine?>(null) }
    val logs = remember { mutableStateListOf<String>() }
    val status = remember { mutableStateMapOf<Int, String>() }

    fun log(msg: String) {
        logs.add(msg)
        if (logs.size > 300) logs.removeAt(0)
    }

    fun fillBook(book: BookOption) {
        if (book.name.isNotBlank()) bookName = book.name
        if (book.url.isNotBlank()) publishUrl = book.url
        progress.saveBook(bookName.trim(), publishUrl.trim())
    }

    // 从作家后台作品列表读书名+发布页链接并填入。手动点按会先跳到
    // 作品管理页再轮询抓取（SPA 渲染慢）；自动读只抓当前页，不抢页面。
    fun readBooks(auto: Boolean) {
        if (readingBooks || running) return
        readingBooks = true
        bookReadMsg = "正在从作家后台读取作品…"
        val cur = webView.url ?: ""
        if (!auto && !cur.contains("book-manage")) {
            popupHolder.close()
            webView.loadUrl(WRITER_URL)
        }
        val deadline = System.currentTimeMillis() + if (auto) 8_000 else 25_000
        fun poll() {
            webView.evaluateJavascript(READ_BOOKS_JS) { value ->
                var found: List<BookOption> = emptyList()
                var login = false
                try {
                    val raw = JSONTokener(value ?: "null").nextValue() as? String ?: ""
                    val obj = JSONObject(raw)
                    login = obj.optBoolean("login")
                    val arr = obj.optJSONArray("books")
                    if (arr != null) {
                        found = (0 until arr.length()).mapNotNull { i ->
                            val o = arr.optJSONObject(i) ?: return@mapNotNull null
                            val b = fixBookOption(
                                BookOption(
                                    o.optString("name").trim(),
                                    o.optString("url").trim(),
                                    o.optString("bookId").trim(),
                                )
                            )
                            if (b.name.isBlank() && b.url.isBlank()) null else b
                        }
                    }
                } catch (_: Exception) {
                }
                when {
                    found.isNotEmpty() -> {
                        readingBooks = false
                        books = found
                        val pick = found.firstOrNull { it.name == bookName.trim() }
                            ?: found.first()
                        fillBook(pick)
                        bookReadMsg = if (found.size == 1) {
                            "已读取并填入《${pick.name.ifBlank { "未命名作品" }}》"
                        } else {
                            "读到 ${found.size} 本，已填《${pick.name}》，点下方可切换"
                        }
                        log("已从作家后台读到 ${found.size} 本作品，填入《${pick.name}》 ${pick.url}")
                    }
                    login && System.currentTimeMillis() > deadline - 20_000 -> {
                        readingBooks = false
                        bookReadMsg = "还没登录：先切到「作家后台」登录，再回来点读取"
                        if (!auto) log("读取作品失败：作家后台未登录。")
                    }
                    System.currentTimeMillis() < deadline -> {
                        Handler(Looper.getMainLooper()).postDelayed({ poll() }, 1500)
                    }
                    else -> {
                        readingBooks = false
                        bookReadMsg = "没读到作品：确认已登录且后台有作品，再点一次读取"
                        if (!auto) log("读取作品失败：作品列表为空或页面未加载完。")
                    }
                }
            }
        }
        Handler(Looper.getMainLooper()).postDelayed({ poll() }, if (auto) 600 else 1800)
    }

    // 切回上传页且书名还空着（或存的是「作品相关」这类错名）时自动读一次
    LaunchedEffect(tab) {
        if (tab == 0 && !autoReadTried &&
            (bookName.isBlank() || bookName.trim() in GENERIC_BOOK_NAMES)
        ) {
            autoReadTried = true
            readBooks(auto = true)
        }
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
                selected = parsed.map { it.index }.toSet() // 默认全选
                startChapter = parsed.firstOrNull()?.index ?: 1
                status.clear()
                fileLabel = "${files.size} 个文件 · 解析 ${parsed.size} 章 · " +
                    "共 ${parsed.sumOf { it.charCount }} 字"
                log("已解析 ${parsed.size} 章。")
            }
        }.start()
    }

    // mode: 0=断点续传 2=从选中章开始传（两个模式，默认选中第一章即从头传）
    fun startUpload(mode: Int) {
        if (running) return
        if (chapters.isEmpty()) { log("先选 txt 文件。"); return }
        if (selected.isEmpty()) { log("先勾选要上传的章节。"); return }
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
        progress.saveBook(bookName.trim(), publishUrl.trim())
        engine = eng
        running = true
        tab = 1 // 切到后台页看自动化过程/随时登录
        val cfg = UploadEngine.Config(
            bookName = bookName.trim(),
            publishUrl = publishUrl.trim(),
            startIndex = if (mode == 2) startChapter
                else startIndex.toIntOrNull() ?: 1,
            minDelaySec = minDelay.toDoubleOrNull() ?: 15.0,
            maxDelaySec = maxDelay.toDoubleOrNull() ?: 35.0,
            dryRun = dryRun,
            uploadAll = false,
            exactStart = mode == 2,
            selectedIndices = selected,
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
                        "先切到下方「作家后台」登录，回本页会自动读作品列表填书名和链接；" +
                            "没填上就点下面按钮重读。登录态会保存，下次免登。",
                        fontSize = 13.sp, color = Muted,
                    )
                    Spacer(Modifier.height(8.dp))
                    Btn(
                        if (readingBooks) "正在读取作品…" else "从作家后台读取书名和链接",
                        accent = false,
                    ) { readBooks(auto = false) }
                    if (bookReadMsg.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text(bookReadMsg, fontSize = 13.sp, color = Accent)
                    }
                    books.forEach { book ->
                        val selected = book.name.isNotBlank() &&
                            book.name == bookName.trim()
                        Spacer(Modifier.height(8.dp))
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                .background(Bg)
                                .border(
                                    1.dp,
                                    if (selected) Accent else Line,
                                    RoundedCornerShape(10.dp),
                                )
                                .clickable { fillBook(book) }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text(
                                (if (selected) "✓ " else "") +
                                    book.name.ifBlank { "未命名作品" },
                                fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = Ink,
                            )
                            if (book.url.isNotBlank()) {
                                Text(book.url, fontSize = 11.sp, color = Muted)
                            }
                        }
                    }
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
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "已选 ${selected.size}/${chapters.size} 章 · 起点第 $startChapter 章",
                                fontSize = 13.sp, color = Accent,
                            )
                            Spacer(Modifier.width(16.dp))
                            Text("全选", fontSize = 13.sp, color = Accent,
                                modifier = Modifier.clickable {
                                    selected = chapters.map { it.index }.toSet()
                                })
                            Spacer(Modifier.width(16.dp))
                            Text("全不选", fontSize = 13.sp, color = Accent,
                                modifier = Modifier.clickable { selected = emptySet() })
                            Spacer(Modifier.width(16.dp))
                            Text("反选", fontSize = 13.sp, color = Accent,
                                modifier = Modifier.clickable {
                                    selected = chapters.map { it.index }
                                        .filter { it !in selected }.toSet()
                                })
                        }
                        Spacer(Modifier.height(8.dp))
                        LazyColumn(Modifier.fillMaxWidth().height(220.dp)) {
                            items(chapters) { ch ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CheckBox(ch.index in selected) { on ->
                                        if (on) {
                                            // 选章即定起点：从这章开始传，
                                            // 这章及以后全部勾选
                                            startChapter = ch.index
                                            selected = chapters.map { it.index }
                                                .filter { it >= ch.index }.toSet()
                                        } else {
                                            selected = selected - ch.index
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        (if (ch.index == startChapter) "▶ " else "") +
                                            "${ch.index}. ${ch.title}",
                                        fontSize = 13.sp,
                                        color = if (ch.index == startChapter) Accent else Ink,
                                        fontWeight = if (ch.index == startChapter)
                                            FontWeight.Bold else FontWeight.Normal,
                                        modifier = Modifier.weight(1f).clickable {
                                            startChapter = ch.index
                                            selected = chapters.map { it.index }
                                                .filter { it >= ch.index }.toSet()
                                            log("已选第 ${ch.index} 章为起点，从这章开始传。")
                                        },
                                    )
                                    Text("${ch.charCount}字", fontSize = 12.sp, color = Muted)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        status[ch.index] ?: "待传",
                                        fontSize = 12.sp,
                                        color = when (status[ch.index]) {
                                            "成功" -> Color(0xFF2E9E5B)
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
                        // progressTick 变化时重读已传进度
                        Text(
                            "已传进度：第 ${progressTick.let { progress.lastUploaded() }} 章",
                            fontSize = 13.sp, color = Accent,
                        )
                    }
                    Text(
                        "不限字数，逐章直接发布；发布设置自动选「是否使用AI=否」。",
                        fontSize = 12.sp, color = Muted,
                    )
                }
                Row {
                    Box(Modifier.weight(1f)) {
                        Btn(if (running) "上传中…" else "断点续传", accent = true) {
                            startUpload(mode = 0)
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.weight(1f)) {
                        Btn(if (running) "上传中…" else "从选中章开始传", accent = true) {
                            startUpload(mode = 2)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row {
                    Box(Modifier.weight(1f)) {
                        Btn("重置进度", accent = false) {
                            progress.resetProgress()
                            status.clear()
                            progressTick++
                            log("进度已重置：下次断点续传从第 1 章开始。")
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.weight(1f)) {
                        Btn("停止", accent = false) { engine?.stopped = true }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "两个模式：断点续传从已传进度下一章接着传；点选某章（▶起点）" +
                        "后点「从选中章开始传」，忽略进度从那章传到最后" +
                        "（默认起点第一章即从头传/全部上传）。",
                    fontSize = 12.sp, color = Muted,
                )
                Spacer(Modifier.height(12.dp))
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
