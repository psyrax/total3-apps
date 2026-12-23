package cc.lab217.emvy

/**
 * BER-TLV value with its children (EMV Book 3). Ported from EMVy Controller's `emvy/core/tlv.py`.
 * `tag` is uppercase hex (e.g. "9F36"); `value` is the raw value bytes (children bytes when
 * constructed, so encoding round-trips).
 */
class Tlv(
    val tag: String,
    val value: ByteArray,
    val children: List<Tlv> = emptyList(),
    val constructed: Boolean = Tags.isConstructed(tag),
) {
    val name: String get() = Tags.name(tag)

    fun interpret(): String = Tags.interpret(tag, value)

    /** First match of [tag] in depth-first order, including this node. */
    fun find(tag: String): Tlv? {
        val t = tag.uppercase()
        if (this.tag == t) return this
        for (c in children) c.find(t)?.let { return it }
        return null
    }

    fun findAll(tag: String): List<Tlv> {
        val t = tag.uppercase()
        val out = ArrayList<Tlv>()
        collect(t, out)
        return out
    }

    private fun collect(tag: String, out: MutableList<Tlv>) {
        if (this.tag == tag) out.add(this)
        for (c in children) c.collect(tag, out)
    }
}

object TlvCodec {
    private fun readTag(data: ByteArray, start: Int): Pair<String, Int> {
        var i = start
        val b0 = data[i].toInt() and 0xFF
        i += 1
        if (b0 and 0x1F == 0x1F) {
            while (i < data.size && (data[i].toInt() and 0x80) != 0) i++
            i += 1
        }
        val end = minOf(i, data.size)
        return Hex.of(data.copyOfRange(start, end)) to end
    }

    private fun readLen(data: ByteArray, start: Int): Pair<Int, Int> {
        var i = start
        val b0 = data[i].toInt() and 0xFF
        i += 1
        if (b0 and 0x80 != 0) {
            val n = b0 and 0x7F
            if (n == 0) return -1 to i
            var length = 0
            for (k in 0 until n) {
                length = (length shl 8) or (if (i + k < data.size) data[i + k].toInt() and 0xFF else 0)
            }
            return length to minOf(i + n, data.size)
        }
        return b0 to i
    }

    /** Parses a BER-TLV sequence; tolerates 00/FF padding between TLVs, like EMVy's parser. */
    fun parse(data: ByteArray, depth: Int = 0): List<Tlv> {
        val out = ArrayList<Tlv>()
        var i = 0
        val n = data.size
        while (i < n) {
            val b = data[i].toInt() and 0xFF
            if (b == 0x00 || b == 0xFF) {
                i++
                continue
            }
            if (i + 1 >= n) break
            val (tag, afterTag) = readTag(data, i)
            i = afterTag
            if (i >= n) break
            var (length, afterLen) = readLen(data, i)
            i = afterLen
            if (length < 0) length = n - i
            if (length < 0 || i + length > n) {
                // truncated TLV: keep what is there (a tolerant reader is the point of the tool)
                length = maxOf(0, n - i)
            }
            val value = data.copyOfRange(i, i + length)
            i += length
            val constructed = Tags.isConstructed(tag)
            val children = if (constructed && value.isNotEmpty()) parse(value, depth + 1) else emptyList()
            out.add(Tlv(tag, value, children, constructed))
        }
        return out
    }

    fun parseHex(hex: String): List<Tlv> = parse(Hex.bytes(hex))

    fun encodeLen(n: Int): ByteArray {
        if (n < 0x80) return byteArrayOf(n.toByte())
        var bits = 0
        var v = n
        while (v > 0) {
            bits += 8
            v = v shr 8
        }
        val count = (bits + 7) / 8
        val out = ByteArray(1 + count)
        out[0] = (0x80 or count).toByte()
        for (k in 0 until count) out[1 + k] = ((n shr (8 * (count - 1 - k))) and 0xFF).toByte()
        return out
    }

    fun encode(t: Tlv): ByteArray {
        val tag = Hex.bytes(t.tag)
        val value = if (t.constructed && t.children.isNotEmpty()) {
            val out = java.io.ByteArrayOutputStream()
            for (c in t.children) out.write(encode(c))
            out.toByteArray()
        } else t.value
        val out = java.io.ByteArrayOutputStream(tag.size + 3 + value.size)
        out.write(tag)
        out.write(encodeLen(value.size))
        out.write(value)
        return out.toByteArray()
    }

    fun encode(list: List<Tlv>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (t in list) out.write(encode(t))
        return out.toByteArray()
    }

    fun tlv(tag: String, value: ByteArray): Tlv = Tlv(tag.uppercase(), value)

    /** A DOL is a concatenation of (tag, length) pairs. */
    fun parseDol(data: ByteArray): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        var i = 0
        while (i < data.size) {
            val (tag, afterTag) = readTag(data, i)
            i = afterTag
            if (i >= data.size) break
            val (length, afterLen) = readLen(data, i)
            i = afterLen
            out.add(tag to length)
        }
        return out
    }

    fun parseDolHex(hex: String): List<Pair<String, Int>> = parseDol(Hex.bytes(hex))

    /** Builds a DOL data field: unknown tags are zero-filled, values trimmed/padded to the DOL length. */
    fun buildDol(dol: List<Pair<String, Int>>, values: Map<String, ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for ((tag, length) in dol) {
            if (length <= 0) continue
            val raw = values[tag.uppercase()] ?: ByteArray(0)
            val v = if (raw.size == length) raw
            else if (raw.size < length) raw + ByteArray(length - raw.size)
            else raw.copyOfRange(0, length)
            out.write(v)
        }
        return out.toByteArray()
    }

    /** A parsed row for the explorer screen: (depth, text label, text value). */
    class Row(val depth: Int, val tag: String, val name: String, val hex: String, val interpret: String)

    fun rows(tlvs: List<Tlv>, depth: Int = 0, out: MutableList<Row> = ArrayList()): List<Row> {
        for (t in tlvs) {
            val interp = t.interpret()
            out.add(Row(depth, t.tag, t.name, Hex.of(t.value), if (interp == Hex.of(t.value)) "" else interp))
            if (t.constructed && t.children.isNotEmpty()) rows(t.children, depth + 1, out)
        }
        return out
    }
}
