package cc.lab217.emvy

/** Hex, byte and ASCII helpers shared by the EMV core. Containers here carry card data: never log them. */
object Hex {
    fun of(b: ByteArray): String = buildString(b.size * 2) {
        for (x in b) append("%02X".format(x.toInt() and 0xFF))
    }

    fun ofSpaced(b: ByteArray): String = b.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    fun bytes(text: String): ByteArray {
        val clean = text.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        require(clean.length % 2 == 0) { "hex impar" }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun bytesOrNull(text: String): ByteArray? = try {
        bytes(text)
    } catch (_: Exception) {
        null
    }

    /** Printable ASCII of a value (non-printable bytes become '.'); no charset surprises. */
    fun printable(b: ByteArray): String = buildString(b.size) {
        for (x in b) append(if (x.toInt() and 0xFF in 0x20..0x7E) (x.toInt() and 0xFF).toChar() else '.')
    }

    /** Only the printable bytes of a value, concatenated (for flag search and ASCII fields). */
    fun asciiOnly(b: ByteArray): String = buildString {
        for (x in b) if (x.toInt() and 0xFF in 0x20..0x7E) append((x.toInt() and 0xFF).toChar())
    }

    /** ASCII string of a tag value as text (trimmed of NULs and padding). */
    fun text(b: ByteArray): String = asciiOnly(b).trim()
}
