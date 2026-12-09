package com.tellex.cloud.ai

import kotlin.math.ln

/**
 * "How do I…" answers come from short help articles shipped with the server (resources/ai/help, listed in index.txt).
 * Each "## " section is one searchable chunk; the article title and keywords count for every chunk of the article.
 * Ranking is BM25 over simple word tokens (Latin and Devanagari), which is plenty for a few dozen sections.
 */
class HelpIndex(private val chunks: List<Chunk>) {
    class Chunk(val article: String, val section: String, val text: String, internal val terms: Map<String, Int>, internal val length: Int)
    class Hit(val article: String, val section: String, val text: String, val score: Double)

    private val avgLen = chunks.map { it.length }.average().takeIf { it > 0 } ?: 1.0
    private val df: Map<String, Int> = chunks.flatMap { it.terms.keys }.groupingBy { it }.eachCount()

    fun search(query: String, limit: Int = 3): List<Hit> {
        val q = tokens(query).distinct()
        if (q.isEmpty()) return emptyList()
        val n = chunks.size.toDouble()
        return chunks.map { c ->
            var s = 0.0
            for (t in q) {
                val f = c.terms[t] ?: continue
                val idf = ln(1 + (n - (df[t] ?: 0) + 0.5) / ((df[t] ?: 0) + 0.5))
                s += idf * (f * (K1 + 1)) / (f + K1 * (1 - B + B * c.length / avgLen))
            }
            Hit(c.article, c.section, c.text, s)
        }.filter { it.score > 0 }.sortedByDescending { it.score }.take(limit)
    }

    companion object {
        private const val K1 = 1.2
        private const val B = 0.75
        private val WORD = Regex("[\\p{L}\\p{M}\\p{N}]+")
        private val STOP = setOf("the", "a", "an", "to", "of", "and", "or", "in", "on", "is", "it", "for", "with", "how", "do", "i", "my", "can",
            "kaise", "kare", "karu", "karein", "kya", "hai", "ka", "ki", "ke", "me", "mein", "se", "ko", "kar", "करें", "कैसे", "है", "का", "की", "के", "में", "से", "को")

        fun tokens(s: String): List<String> = WORD.findAll(s.lowercase()).map { it.value }.filter { it.length > 1 && it !in STOP }.map(::stem).toList()

        /** Very light English stemming so "bills"/"billing" meet "bill". */
        private fun stem(w: String): String = when {
            w.length > 5 && w.endsWith("ing") -> w.dropLast(3)
            w.length > 4 && w.endsWith("es") && !w.endsWith("ses") -> w.dropLast(2)
            w.length > 3 && w.endsWith("s") && !w.endsWith("ss") -> w.dropLast(1)
            else -> w
        }

        /** Parses the shipped articles. */
        fun load(): HelpIndex {
            val names = HelpIndex::class.java.getResource("/ai/help/index.txt")?.readText().orEmpty().lines().map { it.trim() }.filter { it.endsWith(".md") }
            return HelpIndex(names.flatMap { n -> parse(n.removeSuffix(".md"), HelpIndex::class.java.getResource("/ai/help/$n")?.readText().orEmpty()) })
        }

        fun parse(id: String, md: String): List<Chunk> {
            val lines = md.lines()
            val title = lines.firstOrNull { it.startsWith("# ") }?.removePrefix("# ")?.trim() ?: id
            val keywords = lines.firstOrNull { it.startsWith("keywords:") }?.removePrefix("keywords:").orEmpty()
            val out = ArrayList<Chunk>()
            var section = ""; val buf = StringBuilder()
            fun flush() {
                val text = buf.toString().trim()
                if (text.isNotEmpty()) {
                    // title and keywords weigh in for every chunk; the section heading twice
                    val all = tokens("$title $keywords $section $section $text")
                    out += Chunk(title, section, text, all.groupingBy { it }.eachCount(), all.size)
                }
                buf.clear()
            }
            for (l in lines) when {
                l.startsWith("# ") || l.startsWith("keywords:") -> Unit
                l.startsWith("## ") -> { flush(); section = l.removePrefix("## ").trim() }
                else -> buf.append(l).append('\n')
            }
            flush()
            return out
        }
    }
}
