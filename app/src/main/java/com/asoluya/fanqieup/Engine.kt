package com.asoluya.fanqieup

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.WebView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 上传引擎：复刻上游 fanqie-novel-auto-uploader 的原理——
 * 持久登录态浏览器（安卓用 WebView + CookieManager）顺序打开作家后台，
 * 逐章填章节号/标题/正文 → 下一步 → 处理发布提示/风险检测弹窗 →
 * 发布设置（AI=否、不限字数直接发布）→ 确认发布 → 等成功反馈。
 * 严格单线程、低速随机延时、失败有限重试、进度落盘断点续传。
 */
class UploadEngine(
    private val webView: WebView,
    private val log: (String) -> Unit,
    private val onChapter: (index: Int, status: String) -> Unit,
) {
    @Volatile var stopped = false
    private val main = Handler(Looper.getMainLooper())

    data class Config(
        val bookName: String = "",
        val publishUrl: String = "",
        val startIndex: Int = 1,
        val minDelaySec: Double = 15.0,
        val maxDelaySec: Double = 35.0,
        val actionDelaySec: Double = 0.9,
        val dryRun: Boolean = false,
        val maxRetries: Int = 2,
        /** 全部上传：忽略起始章与断点进度，从解析到的第一章起逐章传完。 */
        val uploadAll: Boolean = false,
        /** 指定起始章：严格从 startIndex 开始，忽略断点进度（进度误记时用）。 */
        val exactStart: Boolean = false,
        /** 勾选的章节顺序号；null=全部章节。续传/从头传都只传勾选的。 */
        val selectedIndices: Set<Int>? = null,
    )

    interface Progress {
        fun lastUploaded(): Int
        fun markSuccess(index: Int)
    }

    fun run(chapters: List<Chapter>, cfg: Config, progress: Progress) {
        val sorted = chapters.sortedBy { it.index }
            .filter { cfg.selectedIndices == null || it.index in cfg.selectedIndices }
        val start = when {
            cfg.uploadAll -> sorted.firstOrNull()?.index ?: 1
            cfg.exactStart -> cfg.startIndex
            else -> maxOf(cfg.startIndex, progress.lastUploaded() + 1)
        }
        val pending = if (cfg.uploadAll) sorted else sorted.filter { it.index >= start }
        if (pending.isEmpty()) {
            log("没有待上传章节（未勾选章节，或起始第 $start 章已超过解析结果/已全部传完）。")
            return
        }
        if (cfg.uploadAll) {
            log("全部上传：共 ${pending.size} 章，从第 $start 章起逐章传完" +
                "（忽略起始章与已传进度，平台已有章节会重复发布）。")
        } else if (cfg.exactStart) {
            log("指定起始章：从第 $start 章开始传 ${pending.size} 章" +
                "（忽略已传进度第 ${progress.lastUploaded()} 章）。")
        } else {
            log("待上传 ${pending.size} 章，从第 $start 章开始。")
        }
        for ((done, chapter) in pending.withIndex()) {
            checkStop()
            onChapter(chapter.index, "上传中")
            var lastError: Exception? = null
            var ok = false
            for (attempt in 1..(cfg.maxRetries + 1)) {
                checkStop()
                try {
                    uploadSingle(chapter, cfg)
                    ok = true
                    break
                } catch (e: Exception) {
                    lastError = e
                    if (stopped) throw e
                    log("第 ${chapter.index} 章第 $attempt 次失败：${e.message}")
                    if (attempt <= cfg.maxRetries) sleep(cfg.minDelaySec + attempt * 3)
                }
            }
            if (!ok) {
                onChapter(chapter.index, "失败")
                throw RuntimeException("第 ${chapter.index} 章上传失败：${lastError?.message}")
            }
            progress.markSuccess(chapter.index)
            onChapter(chapter.index, "成功")
            log("第 ${chapter.index} 章完成：${chapter.title}")
            if (done < pending.lastIndex) {
                val delay = Random.nextDouble(cfg.minDelaySec, maxOf(cfg.minDelaySec, cfg.maxDelaySec))
                log("节流等待 ${"%.1f".format(delay)}s（低并发防风控）")
                sleep(delay)
            }
        }
        log("全部上传完成。")
    }

    /**
     * 「版本冲突提示」弹窗：自动选「继续编辑本地」（橙色按钮，精确文案，
     * 不会误点「选择云端版本」）。重传已存草稿的章节时编辑器会弹此窗，
     * 不处理会一直挡住填表/下一步。返回是否点过。
     */
    private fun dismissVersionConflict(cfg: Config): Boolean {
        if (!evalBool(
                "return fq.hasText(['版本冲突提示','选择云端版本','继续编辑本地'])"
            )
        ) return false
        if (!evalBool("return fq.clickText(['继续编辑本地'])")) return false
        log("版本冲突弹窗：已自动选「继续编辑本地」。")
        sleep(cfg.actionDelaySec)
        return true
    }

    private fun uploadSingle(chapter: Chapter, cfg: Config) {
        ensureEditor(cfg)
        dismissVersionConflict(cfg)
        // 已编辑/草稿提示：取消并清空平台自动填入
        if (evalBool("return fq.hasText(['已编辑','继续编辑','未发布'])")) {
            evalBool("return fq.clickText(['取消','放弃','关闭','不用了','重新创建'])")
            sleep(cfg.actionDelaySec)
        }
        evalBool("fq.clearAll(); return true")
        // 番茄序号框只收阿拉伯数字：第一章→序号填 1，标题只填纯章名
        val filledNo = evalBool(
            "return fq.setChapterNo(${jsStr(chapter.number.toString())})"
        )
        if (!filledNo) throw RuntimeException("未定位到章节序号输入框（第__章的空位）")
        sleep(cfg.actionDelaySec)
        val noValue = evalStr("return fq.chapterNoValue()")
        if (noValue != chapter.number.toString()) {
            throw RuntimeException("章节序号填入后校验失败：期望 ${chapter.number}，实际「$noValue」")
        }
        val titleValue = chapter.pureTitle.ifEmpty { chapter.title }
        log("填入序号 ${chapter.number}，标题「$titleValue」")
        if (!evalBool("return fq.setBySel(${jsArray(TITLE_SEL)}, ${jsStr(titleValue)})")) {
            throw RuntimeException("未定位到标题输入框")
        }
        sleep(cfg.actionDelaySec)
        if (!evalBool("return fq.setBySel(${jsArray(CONTENT_SEL)}, ${jsB64(chapter.content)})")) {
            throw RuntimeException("未定位到正文输入框")
        }
        sleep(cfg.actionDelaySec)
        if (cfg.dryRun) {
            log("dry-run：已填好第 ${chapter.index} 章，未点发布。")
            return
        }
        // 一切输入完停顿 5 秒等草稿同步到云端再点下一步，
        // 立刻点下一步会和自动保存撞出「版本冲突提示」。
        log("输入完成，等待 5 秒同步草稿…")
        sleep(5.0)
        dismissVersionConflict(cfg)
        if (!evalBool("return fq.clickText(['下一步']) || fq.clickPrimary()")) {
            throw RuntimeException("未定位到「下一步」按钮")
        }
        sleep(cfg.actionDelaySec)
        advanceToPublishSettings(cfg)
        handlePublishSettings(cfg)
        // 确认后等成功反馈 / 回到章节管理页
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            checkStop()
            dismissVersionConflict(cfg)
            val state = evalStr("return fq.state()")
            if (state.contains("success") || state.contains("manage")) return
            if (state.contains("error")) throw RuntimeException("页面提示发布异常/超限，请看后台页面")
            sleep(0.8)
        }
        throw RuntimeException("点击发布后未检测到成功提示")
    }

    /** 等编辑器就绪：管理页点新建章节、书目页点目标书、未登录时等待用户在后台页登录。 */
    private fun ensureEditor(cfg: Config) {
        val deadline = System.currentTimeMillis() + 600_000
        var lastNav = 0L
        var lastLog = 0L
        while (System.currentTimeMillis() < deadline) {
            checkStop()
            val state = evalStr("return fq.state()")
            if (state.contains("editor")) return
            val now = System.currentTimeMillis()
            if (state.contains("manage")) {
                if (evalBool("return fq.clickText(['新建章节','创建章节'])")) {
                    sleep(2.0); continue
                }
            }
            if (now - lastNav > 12_000) {
                lastNav = now
                when {
                    cfg.publishUrl.isNotBlank() && !state.contains("publish") ->
                        navigate(cfg.publishUrl)
                    cfg.bookName.isNotBlank() && evalBool(
                        "return fq.clickText([${jsStr(cfg.bookName)}])"
                    ) -> sleep(2.0)
                    !state.contains("writer") ->
                        navigate("https://fanqienovel.com/main/writer/book-manage")
                }
            }
            if (now - lastLog > 10_000) {
                lastLog = now
                log("等待编辑器：若未登录，请切到「作家后台」页登录并打开目标书的创建章节页，程序会自动继续。")
            }
            sleep(1.0)
        }
        throw RuntimeException("等待登录/编辑器超时")
    }

    private fun advanceToPublishSettings(cfg: Config) {
        // 全面检测可能耗时较长，给足等待；弹窗只点一次，避免重复触发检测。
        val deadline = System.currentTimeMillis() + 180_000
        var clickedFullCheck = false
        var loggedWaitingCheck = false
        var waitedAfterDetection = false
        while (System.currentTimeMillis() < deadline) {
            checkStop()
            if (evalBool("return fq.hasText(['发布设置'])")) {
                // 检测完立刻进发布设置点确认会卡住：先停 5 秒再往下走。
                if (clickedFullCheck && !waitedAfterDetection) {
                    log("全面检测完成，等待 5 秒再进入发布设置…")
                    sleep(5.0)
                    waitedAfterDetection = true
                }
                return
            }
            var handled = dismissVersionConflict(cfg)
            // 「请选择内容检测方式」弹窗：自动选全面检测（橙色按钮，精确文案
            // 「全面检测」，不会误点「仅基础检测」）。
            if (!clickedFullCheck && evalBool(
                    "return fq.hasText(['请选择内容检测方式','全面检测','仅基础检测'])"
                )
            ) {
                if (evalBool("return fq.clickText(['全面检测'])")) {
                    clickedFullCheck = true
                    handled = true
                    log("内容检测弹窗：已自动选「全面检测」，等待检测完成…")
                }
            }
            if (clickedFullCheck && !handled && !loggedWaitingCheck &&
                evalBool("return fq.hasText(['检测中','正在检测','内容检测'])")
            ) {
                loggedWaitingCheck = true
                log("全面检测进行中，继续等待进入发布设置…")
            }
            if (evalBool("return fq.hasText(['发布提示','检测到你','检测完成','风险检测结果'])")) {
                // 检测刚完成别立刻点下一步/提交，停 5 秒等页面状态同步，
                // 否则会卡在发布设置弹窗点不动。
                if (clickedFullCheck && !waitedAfterDetection) {
                    log("全面检测完成，等待 5 秒再点下一步…")
                    sleep(5.0)
                    waitedAfterDetection = true
                }
                handled = evalBool(
                    "return fq.clickText(['确定提交','提交','继续发布','去提交','继续','确定'])"
                ) || handled
            }
            if (evalBool("return fq.hasText(['内容风险检测','是否进行内容风险检测'])")) {
                handled = evalBool("return fq.clickText(['确定','确认','继续'])") || handled
            }
            if (!handled) sleep(0.5) else sleep(cfg.actionDelaySec)
        }
        throw RuntimeException("未能进入发布设置弹窗（全面检测可能超时或页面卡住）")
    }

    private fun handlePublishSettings(cfg: Config) {
        // 是否使用 AI = 否：点完回读校验选中态，没选上重试，
        // 校验不过宁可停下也不带错声明发布。
        var aiNoSelected = false
        for (attempt in 1..5) {
            checkStop()
            if (evalStr("return fq.aiNoState()") == "selected") {
                aiNoSelected = true
                break
            }
            evalBool("return fq.clickAiNo()")
            sleep(cfg.actionDelaySec)
        }
        if (!aiNoSelected && evalStr("return fq.aiNoState()") == "selected") {
            aiNoSelected = true
        }
        if (!aiNoSelected) {
            log("AI=否 诊断：" + evalStr("return fq.aiNoDebug()"))
            throw RuntimeException("发布设置「是否使用AI」未能选上「否」，已停下未提交")
        }
        log("发布设置：是否使用AI=否 已确认。")
        // 不限字数：确保定时发布开关关闭，逐章直接发布
        evalBool("return fq.setSchedule(false, '', '')")
        sleep(cfg.actionDelaySec)
        // 检测完/发布设置打开后停 5 秒再确认提交，立刻点会卡在此弹窗。
        log("发布设置已就绪，等待 5 秒再确认提交…")
        sleep(5.0)
        dismissVersionConflict(cfg)
        // 按钮实际文案是「确认提交」，精确匹配必须带上它。
        if (!evalBool("return fq.clickText(['确认提交','确认发布','确认','提交'])")) {
            throw RuntimeException("未定位到发布设置确认按钮")
        }
        sleep(cfg.actionDelaySec)
    }

    // ---------- WebView / JS 桥 ----------

    private fun navigate(url: String) {
        main.post { webView.loadUrl(url) }
        sleep(2.5)
    }

    private fun evalStr(body: String): String {
        val script = HELPER_JS + "\n(function(){ try { var r = (function(){ $body })(); " +
            "return (r === undefined || r === null) ? '' : String(r); } catch(e) { return 'ERR:' + e; } })()"
        val latch = CountDownLatch(1)
        var result = ""
        main.post {
            webView.evaluateJavascript(script) { value ->
                result = unquoteJs(value)
                latch.countDown()
            }
        }
        if (!latch.await(15, TimeUnit.SECONDS)) return ""
        return result
    }

    private fun evalBool(body: String): Boolean = evalStr(body) == "true"

    private fun unquoteJs(value: String?): String {
        if (value == null || value == "null") return ""
        var s = value
        if (s.length >= 2 && s.first() == '"' && s.last() == '"') {
            s = s.substring(1, s.length - 1)
                .replace("\\\"", "\"").replace("\\n", "\n")
                .replace("\\u003C", "<").replace("\\\\", "\\")
        }
        return s
    }

    private fun jsStr(s: String): String =
        "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"

    private fun jsArray(items: List<String>): String =
        "[" + items.joinToString(",") { jsStr(it) } + "]"

    /** 正文走 Base64 进 JS，避免转义地狱。 */
    private fun jsB64(s: String): String {
        val b64 = Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "fq.b64('$b64')"
    }

    private fun sleep(sec: Double) {
        var remain = (sec * 1000).toLong()
        while (remain > 0) {
            checkStop()
            val step = minOf(remain, 250L)
            Thread.sleep(step)
            remain -= step
        }
    }

    private fun checkStop() {
        if (stopped) throw RuntimeException("已停止")
    }

    companion object {
        private val CHAPTER_NO_SEL = listOf(
            "input[placeholder*='章']", "input[aria-label*='章节']", "input[type='number']",
        )
        private val TITLE_SEL = listOf(
            "input[placeholder*='标题']", "textarea[placeholder*='标题']",
        )
        private val CONTENT_SEL = listOf(
            "textarea[placeholder*='正文']", "div[contenteditable='true']", ".ProseMirror",
        )

        // 页面自动化助手（选择器/文案同上游默认配置）
        private const val HELPER_JS = """
window.fq = window.fq || (function(){
  function vis(el){ if(!el) return false; var r=el.getBoundingClientRect();
    var st=getComputedStyle(el);
    return r.width>0 && r.height>0 && st.display!=='none' && st.visibility!=='hidden'; }
  function bySel(list){ for(var i=0;i<list.length;i++){
      var els=document.querySelectorAll(list[i]);
      for(var j=0;j<els.length;j++){ if(vis(els[j])) return els[j]; } }
    return null; }
  function allTextEls(){ return document.querySelectorAll(
    'button,a,label,[role=button],[role=radio],span,div'); }
  function byText(texts){ var els=allTextEls(); var best=null;
    for(var t=0;t<texts.length;t++){
      for(var i=0;i<els.length;i++){ var el=els[i];
        if(!vis(el)) continue;
        var txt=(el.innerText||el.textContent||'').trim();
        if(txt===texts[t]){ if(el.tagName==='BUTTON'||el.tagName==='A') return el;
          if(!best) best=el; } }
      if(best) return best; }
    return null; }
  function setVal(el,val){ el.focus();
    if(el.isContentEditable){
      var sel=window.getSelection(); sel.selectAllChildren(el);
      var ok=false;
      try{ ok=document.execCommand('insertText',false,val); }catch(e){}
      if(!ok){ el.textContent=val; }
      el.dispatchEvent(new InputEvent('input',{bubbles:true}));
    } else {
      var proto = el.tagName==='TEXTAREA' ? HTMLTextAreaElement.prototype
                                          : HTMLInputElement.prototype;
      var setter=Object.getOwnPropertyDescriptor(proto,'value').set;
      setter.call(el,val);
      el.dispatchEvent(new Event('input',{bubbles:true}));
      el.dispatchEvent(new Event('change',{bubbles:true}));
    }
    return true; }
  function chapterNoEl(){
    var title=bySel(["input[placeholder*='标题']","textarea[placeholder*='标题']"]);
    var inputs=document.querySelectorAll('input'); var best=null; var bestScore=0;
    for(var i=0;i<inputs.length;i++){ var el=inputs[i];
      if(!vis(el)||el===title) continue;
      var type=(el.type||'text').toLowerCase();
      if(['checkbox','radio','file','hidden','button','submit','date','time'].indexOf(type)>=0) continue;
      var ph=(el.placeholder||'')+' '+(el.getAttribute('aria-label')||'');
      if(ph.indexOf('标题')>=0||ph.indexOf('搜索')>=0) continue;
      var score=0;
      if(/序号|章节号/.test(ph)) score+=100;
      if(ph.indexOf('章')>=0) score+=60;
      if(type==='number') score+=50;
      var node=el;
      for(var d=0;d<5&&node;d++){ node=node.parentElement; if(!node) break;
        var t=(node.innerText||'').replace(/\s+/g,'');
        if(t.length<=40&&t.indexOf('第')>=0&&t.indexOf('章')>=0){ score+=80; break; } }
      var prev=el.previousSibling, next=el.nextSibling;
      if(prev&&(prev.textContent||'').indexOf('第')>=0) score+=40;
      if(next&&(next.textContent||'').indexOf('章')>=0) score+=40;
      var r=el.getBoundingClientRect();
      if(title&&(el.compareDocumentPosition(title)&Node.DOCUMENT_POSITION_FOLLOWING)){
        score+=30; if(r.width<160) score+=20; }
      if(score>bestScore){ bestScore=score; best=el; } }
    return bestScore>0?best:null; }
  return {
    b64: function(s){ var bin=atob(s); var bytes=new Uint8Array(bin.length);
      for(var i=0;i<bin.length;i++) bytes[i]=bin.charCodeAt(i);
      return new TextDecoder('utf-8').decode(bytes); },
    setBySel: function(list,val){ var el=bySel(list); return el ? setVal(el,val) : false; },
    setChapterNo: function(val){ var el=chapterNoEl(); if(!el) return false;
      setVal(el,val);
      el.dispatchEvent(new InputEvent('input',{bubbles:true,data:val,inputType:'insertText'}));
      el.blur(); return true; },
    chapterNoValue: function(){ var el=chapterNoEl(); return el ? (el.value||'') : ''; },
    clearAll: function(){
      var sels=["input[placeholder*='章']","input[placeholder*='标题']",
        "textarea[placeholder*='正文']","div[contenteditable='true']",".ProseMirror"];
      for(var i=0;i<sels.length;i++){ var el=bySel([sels[i]]);
        if(el) setVal(el,''); }
      var no=chapterNoEl(); if(no) setVal(no,'');
      return true; },
    clickText: function(texts){ var el=byText(texts);
      if(!el) return false; el.scrollIntoView({block:'center'}); el.click(); return true; },
    clickPrimary: function(){ var el=bySel(['button.ant-btn-primary','button.arco-btn-primary']);
      if(!el) return false; el.click(); return true; },
    hasText: function(texts){ var body=document.body ? document.body.innerText : '';
      for(var i=0;i<texts.length;i++){ if(body.indexOf(texts[i])>=0) return true; }
      return false; },
    aiRow: function(){
      var els=document.querySelectorAll('span,div,label,p');
      var best=null;
      for(var i=0;i<els.length;i++){ var el=els[i];
        if(!vis(el)) continue;
        var t=(el.innerText||'').replace(/\s+/g,'');
        if(t.indexOf('是否使用AI')>=0 && t.length<30){
          if(!best || t.length<(best.innerText||'').replace(/\s+/g,'').length) best=el; } }
      return best; },
    aiOptionEl: function(word){
      // 番茄发布设置的「是/否」未必是 label/radio，可能是普通 div/span
      // 自绘单选。旧版只认 label,[role=radio]，找不到就永远选不上。
      // 改为：在「是否使用AI」行附近找文本恰为该词的最小可见元素，
      // 再上溯到可点击的选项容器（label/radio/带圆点子元素的那层）。
      var row=this.aiRow();
      var els=document.querySelectorAll('label,[role=radio],span,div,a,button');
      var best=null, bestScore=-1e9;
      for(var i=0;i<els.length;i++){ var el=els[i];
        if(!vis(el)) continue;
        if((el.innerText||'').trim()!==word) continue;
        var r=el.getBoundingClientRect();
        if(r.width>220 || r.height>80) continue;
        var score=0;
        if(el.tagName==='LABEL' || el.getAttribute('role')==='radio') score+=50;
        score-=r.width/10;
        if(row){ var rr=row.getBoundingClientRect();
          score-=Math.abs(r.top-rr.top)/2;
          var a=el, depth=0, common=false;
          while(a && depth<8){ if(a.contains && a.contains(row)){ common=true; break; }
            a=a.parentElement; depth++; }
          if(common) score+=(8-depth)*20; }
        if(score>bestScore){ bestScore=score; best=el; } }
      if(!best) return null;
      var node=best;
      for(var d=0;d<4;d++){ var p=node.parentElement; if(!p) break;
        var pt=(p.innerText||'').trim();
        if(pt!==word) break;
        node=p;
        if(node.tagName==='LABEL' || node.getAttribute('role')==='radio') break; }
      return node; },
    aiNoEl: function(){ return this.aiOptionEl('否'); },
    aiSelState: function(el){
      if(!el) return 'notfound';
      var nodes=[el], p=el.parentElement, d=0;
      while(p && d<3){ nodes.push(p); p=p.parentElement; d++; }
      var desc=el.querySelectorAll ? el.querySelectorAll('*') : [];
      for(var i=0;i<desc.length;i++) nodes.push(desc[i]);
      for(var n=0;n<nodes.length;n++){ var node=nodes[n];
        if(node.tagName==='INPUT' && node.checked) return 'selected';
        if(node.getAttribute && node.getAttribute('aria-checked')==='true')
          return 'selected';
        var cls=' '+((node.className&&node.className.baseVal!==undefined)
          ? node.className.baseVal : (node.className||''))+' ';
        if(/checked|selected|is-active|[-_]active[-_ ]/.test(cls)) return 'selected'; }
      // 自绘圆点：选中时圆点/边框是橙红色，未选是灰色。比「是」更橙即选中。
      function orangeScore(root){
        var all=[root], ds=root.querySelectorAll?root.querySelectorAll('*'):[];
        for(var i=0;i<ds.length;i++) all.push(ds[i]);
        var best=0;
        for(var j=0;j<all.length;j++){ var st=getComputedStyle(all[j]);
          var cols=[st.backgroundColor, st.borderTopColor, st.color];
          for(var c=0;c<cols.length;c++){ var m=/rgba?\((\d+),\s*(\d+),\s*(\d+)/.exec(cols[c]||'');
            if(m){ var R=+m[1],G=+m[2],B=+m[3];
              if(R>200 && G>40 && G<170 && B<110) best=Math.max(best,R-G); } } }
        return best; }
      var noScore=orangeScore(el);
      var yesEl=this.aiOptionEl('是');
      var yesScore=yesEl?orangeScore(yesEl):0;
      if(noScore>60 && noScore>yesScore+30) return 'selected';
      return 'unselected'; },
    aiNoState: function(){ return this.aiSelState(this.aiNoEl()); },
    aiNoDebug: function(){ var el=this.aiNoEl();
      if(!el) return 'notfound row='+(this.aiRow()?'yes':'no');
      return el.tagName+'.'+(el.className||'')+' state='+this.aiNoState()+
        ' html='+(el.outerHTML||'').slice(0,220); },
    clickAiNo: function(){ var el=this.aiNoEl(); if(!el) return false;
      if(this.aiNoState()==='selected') return true;
      el.scrollIntoView({block:'center'});
      var targets=[];
      var input=el.querySelector ? el.querySelector('input[type=radio],input[type=checkbox]') : null;
      if(input) targets.push(input);
      targets.push(el);
      var kids=el.querySelectorAll ? el.querySelectorAll('span,div') : [];
      for(var i=0;i<kids.length;i++) targets.push(kids[i]);
      if(el.htmlFor){ var f=document.getElementById(el.htmlFor); if(f) targets.push(f); }
      // React 自绘单选常只认真实指针事件序列，裸 .click() 点不上；
      // 逐个目标发 pointer/mouse 全套事件再补 .click()。
      for(var t=0;t<targets.length;t++){ var tg=targets[t];
        try{
          var r=tg.getBoundingClientRect();
          var opts={bubbles:true,cancelable:true,view:window,
            clientX:r.left+r.width/2,clientY:r.top+r.height/2};
          tg.dispatchEvent(new PointerEvent('pointerdown',opts));
          tg.dispatchEvent(new MouseEvent('mousedown',opts));
          tg.dispatchEvent(new PointerEvent('pointerup',opts));
          tg.dispatchEvent(new MouseEvent('mouseup',opts));
          tg.dispatchEvent(new MouseEvent('click',opts));
        }catch(e){}
        try{ tg.click(); }catch(e){}
        if(this.aiNoState()==='selected') return true; }
      return this.aiNoState()==='selected'; },
    setSchedule: function(on,date,time){
      var sw=bySel(["[role='switch']","button[role='switch']"]);
      if(sw){ var cur=sw.getAttribute('aria-checked')==='true' ||
          (sw.className||'').indexOf('checked')>=0;
        if(cur!==on) sw.click(); }
      if(!on) return true;
      var d=bySel(["input[placeholder*='日期']","input[placeholder*='YYYY']",
                   "input[aria-label*='日期']"]);
      if(d) setVal(d,date);
      var t=bySel(["input[placeholder*='时间']","input[placeholder*='HH']",
                   "input[aria-label*='时间']"]);
      if(t) setVal(t,time);
      var ok=byText(['确定']); if(ok) ok.click();
      return true; },
    state: function(){ var url=location.href; var body=document.body?document.body.innerText:'';
      var parts=[url];
      var title=bySel(["input[placeholder*='标题']","textarea[placeholder*='标题']"]);
      var content=bySel(["textarea[placeholder*='正文']",
        "div[contenteditable='true']",".ProseMirror"]);
      if(title&&content) parts.push('editor');
      if(url.indexOf('/manage')>=0||url.indexOf('chapter-manage')>=0) parts.push('manage');
      if(url.indexOf('/publish')>=0) parts.push('publish');
      if(url.indexOf('/main/writer')>=0) parts.push('writer');
      // 注意：不能把「已保存到云端/保存成功」当发布成功——那是编辑器
      // 草稿自动保存，填完正文就常驻页面，会导致未发布也记进度跳章。
      var ok=['发布成功','提交成功','章节发布成功'];
      for(var i=0;i<ok.length;i++){ if(body.indexOf(ok[i])>=0) parts.push('success'); }
      var err=['发布失败','请求过于频繁','操作过于频繁','超过当日上限','当日字数'];
      for(var j=0;j<err.length;j++){ if(body.indexOf(err[j])>=0) parts.push('error'); }
      return parts.join('|'); }
  };
})();
"""
    }
}
