package com.asoluya.fanqieup

data class Chapter(
    val index: Int,
    val title: String,
    val content: String,
) {
    val charCount: Int get() = content.replace("\n", "").length
    /** 章节号（标题里解析，解析不到用顺序号） */
    val number: Int get() = splitTitle().first
    /** 去掉「第X章」后的纯标题 */
    val pureTitle: String get() = splitTitle().second

    private fun splitTitle(): Pair<Int, String> {
        val m = Regex("""^\s*第\s*0*([0-9]+)\s*章\s*(.*)$""").find(title)
            ?: return index to title
        val n = m.groupValues[1].toIntOrNull() ?: index
        return n to m.groupValues[2].trim()
    }
}

private val CHAPTER_TITLE =
    Regex("""^\s*第\s*([0-9零〇一二三四五六七八九十百千万两]+)\s*章(?:\s*[：:、\-]?\s*(.*))?$""")

/** 清洗：统一换行、去行尾空格、去夹心空行、折叠多空行（同上游 text_cleaner 原理）。 */
fun cleanNovelText(raw: String): String {
    val lines = raw.replace("\r\n", "\n").replace("\r", "\n")
        .split("\n").map { it.trimEnd(' ', '\t', '　') }
    val nextNonEmpty = BooleanArray(lines.size)
    var seenAfter = false
    for (i in lines.indices.reversed()) {
        nextNonEmpty[i] = seenAfter
        if (lines[i].isNotBlank()) seenAfter = true
    }
    val out = mutableListOf<String>()
    var seenBefore = false
    for (i in lines.indices) {
        val line = lines[i]
        if (line.isNotBlank()) {
            out.add(line); seenBefore = true; continue
        }
        if (seenBefore && nextNonEmpty[i]) continue // 夹心空行去掉
        if (out.isEmpty() || out.last() == "") continue
        out.add("")
    }
    while (out.isNotEmpty() && out.last() == "") out.removeAt(out.lastIndex)
    return out.joinToString("\n")
}

/** 按「第XXX章」拆章（同上游 chapter_parser 原理）。 */
fun parseChapters(text: String): List<Chapter> {
    val chapters = mutableListOf<Chapter>()
    var title = ""
    var index = 0
    val buffer = mutableListOf<String>()
    fun flush() {
        if (title.isNotEmpty()) {
            chapters.add(Chapter(index, title, buffer.joinToString("\n").trim()))
            buffer.clear()
        }
    }
    for (raw in text.split("\n")) {
        val line = raw.trim()
        if (CHAPTER_TITLE.matches(line)) {
            flush()
            index += 1
            title = line
        } else if (title.isNotEmpty()) {
            buffer.add(raw)
        }
    }
    flush()
    return chapters
}

/** 多文件批量：每个 txt 可含多章，也可一文件一章（无章标题时用文件名当标题）。 */
fun parseFiles(files: List<Pair<String, String>>): List<Chapter> {
    val all = mutableListOf<Chapter>()
    for ((name, text) in files) {
        val cleaned = cleanNovelText(text)
        val parsed = parseChapters(cleaned)
        if (parsed.isNotEmpty()) {
            all.addAll(parsed)
        } else if (cleaned.isNotBlank()) {
            val title = name.removeSuffix(".txt").removeSuffix(".TXT").trim()
            all.add(Chapter(0, title.ifEmpty { "未命名章节" }, cleaned.trim()))
        }
    }
    return all.mapIndexed { i, c -> c.copy(index = i + 1) }
}
