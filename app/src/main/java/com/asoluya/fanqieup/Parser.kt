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
        val m = Regex("""^\s*第\s*([0-9]+|[零〇一二三四五六七八九十百千万两]+)\s*章\s*[：:、\-]?\s*(.*)$""").find(title)
            ?: return index to title
        val raw = m.groupValues[1]
        val n = raw.toIntOrNull() ?: chineseNumberToInt(raw) ?: index
        return n to m.groupValues[2].trim()
    }
}

/** 中文数字转阿拉伯：第一章→1、第十一章→11、第一百零三章→103。番茄序号框只收阿拉伯数字。 */
fun chineseNumberToInt(s: String): Int? {
    val digits = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3,
        '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
    val units = mapOf('十' to 10, '百' to 100, '千' to 1000)
    var section = 0; var number = 0; var seen = false
    for (c in s) {
        when {
            digits.containsKey(c) -> { number = digits[c]!!; seen = true }
            units.containsKey(c) -> {
                if (number == 0 && !seen) number = 1
                section += number * units[c]!!; number = 0; seen = true
            }
            c == '万' -> { section = (section + number) * 10000; number = 0; seen = true }
            else -> return null
        }
    }
    val result = section + number
    return if (seen && result > 0) result else null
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
