package cc.lab217.emvy

/** Flag / pattern search over labelled data blobs, ported from EMVy's `emvy/core/search.py`. */
object Search {
    val DEFAULT_PATTERNS = listOf(
        "flag\\{[^}]{0,120}\\}",
        "ctf\\{[^}]{0,120}\\}",
        "[A-Za-z0-9_]{2,20}\\{[^}]{2,120}\\}",
        "FLAG[-_: ][A-Za-z0-9_]{4,}",
    )

    class Blob(val source: String, val hex: String)

    class Hit(val source: String, val match: String, val where: String, val context: String)

    fun search(blobs: List<Blob>, patterns: List<String> = DEFAULT_PATTERNS, caseInsensitive: Boolean = true): List<Hit> {
        val opts = if (caseInsensitive) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val compiled = patterns.mapNotNull { runCatching { Regex(it, opts) }.getOrNull() }
        val hits = ArrayList<Hit>()
        for (b in blobs) {
            val raw = Hex.bytesOrNull(b.hex) ?: continue
            val candidates = listOf(
                "ascii" to Hex.printable(raw),
                "hex-decoded" to Hex.asciiOnly(raw),
                "hex" to Hex.of(raw),
            )
            for ((where, text) in candidates) {
                for (rx in compiled) {
                    for (m in rx.findAll(text)) {
                        val start = maxOf(0, m.range.first - 12)
                        val end = minOf(text.length, m.range.last + 1 + 12)
                        hits.add(Hit(b.source, m.value, where, text.substring(start, end)))
                    }
                }
            }
        }
        val seen = HashSet<String>()
        return hits.filter { seen.add(it.source + "\u0000" + it.match) }
    }
}
