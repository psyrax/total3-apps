package cc.lab217.emvy

/** Common APDU templates for the console: name shown on the chip, hex without spaces. */
object ApduPresets {
    val COMMON: List<Pair<String, String>> = listOf(
        "PPSE" to "00A404000E325041592E5359532E444446303100",
        "PSE" to "00A404000E315041592E5359532E444446303100",
        "VISA" to "00A4040007A000000003101000",
        "MC" to "00A4040007A000000004101000",
        "AMEX" to "00A4040006A0000000250100",
        "CARNET" to "00A4040008A000000724101000",
        "GPO" to "80A8000002830000",
        "READ REC" to "00B2010C00",
        "GET ATC" to "80CA9F3600",
        "PIN TRY" to "80CA9F1700",
        "GET CPLC" to "80CA9F7F00",
        "LOG FMT" to "80CA9F4F00",
        "CHALLENGE" to "0084000008",
        "READ BIN" to "00B0000000",
    )
}

/**
 * Builds APDU probe sets from a known command for the APDU console: each header field swept one
 * at a time (CLA, INS, P1, P2, Le) plus seeded random perturbations. Any candidate the card gate
 * would refuse ([Refusal.refusal]: PIN, GENERATE AC, issuer authentication) is dropped here, so
 * a generated set can always be sent. Ported from Sigint's `ApduMutations.kt`.
 */
object ApduMutations {
    private val CLA = intArrayOf(0x00, 0x80, 0x8C, 0x0C, 0x10, 0x90)
    private val INS = intArrayOf(0xA4, 0xB2, 0xCA, 0xB0, 0x84, 0xC0, 0x88, 0xAE, 0x20, 0x24, 0x2C)
    private val P1 = intArrayOf(0x00, 0x01, 0x02, 0x04, 0x08, 0x0C, 0x10, 0x20, 0x80, 0x81, 0xFF)
    private val P2 = intArrayOf(0x00, 0x01, 0x04, 0x08, 0x0C, 0x10, 0x20, 0x80, 0x84, 0xFF)
    private val LE = intArrayOf(0x00, 0x01, 0x04, 0x08, 0x10, 0x20, 0x7F)
    const val MAX = 64

    private class Shape(val data: ByteArray, val le: Int?) {
        fun build(cla: Int, ins: Int, p1: Int, p2: Int, data: ByteArray, le: Int?): ByteArray {
            val out = java.io.ByteArrayOutputStream(4 + data.size + 2)
            out.write(cla and 0xFF)
            out.write(ins and 0xFF)
            out.write(p1 and 0xFF)
            out.write(p2 and 0xFF)
            if (data.isNotEmpty()) {
                out.write(data.size and 0xFF)
                out.write(data)
            }
            if (le != null) out.write(le and 0xFF)
            return out.toByteArray()
        }
    }

    private fun shapeOf(base: ByteArray): Shape = when {
        base.size < 5 -> Shape(ByteArray(0), null)
        base.size == 5 -> Shape(ByteArray(0), base[4].toInt() and 0xFF)
        else -> {
            val lc = base[4].toInt() and 0xFF
            if (base.size < 5 + lc) Shape(base.copyOfRange(5, base.size), null)
            else {
                val data = base.copyOfRange(5, 5 + lc)
                val le = if (base.size > 5 + lc) base[5 + lc].toInt() and 0xFF else null
                Shape(data, le)
            }
        }
    }

    fun generate(base: ByteArray, randomCount: Int = 12, seed: Long = System.nanoTime(), allowPin: Boolean = false): List<ByteArray> {
        if (base.size < 4) return emptyList()
        val shape = shapeOf(base)
        val seen = HashSet<String>()
        val out = ArrayList<ByteArray>()
        fun add(candidate: ByteArray) {
            if (candidate.size < 4 || out.size >= MAX) return
            if (candidate.contentEquals(base)) return
            if (Refusal.refusal(candidate, allowPinVerify = allowPin) != null) return
            val key = Hex.of(candidate)
            if (seen.add(key)) out.add(candidate)
        }
        val cla0 = base[0].toInt() and 0xFF
        val ins0 = base[1].toInt() and 0xFF
        val p10 = base[2].toInt() and 0xFF
        val p20 = base[3].toInt() and 0xFF
        for (v in CLA) add(shape.build(v, ins0, p10, p20, shape.data, shape.le))
        for (v in INS) add(shape.build(cla0, v, p10, p20, shape.data, shape.le))
        for (v in P1) add(shape.build(cla0, ins0, v, p20, shape.data, shape.le))
        for (v in P2) add(shape.build(cla0, ins0, p10, v, shape.data, shape.le))
        for (v in LE) add(shape.build(cla0, ins0, p10, p20, shape.data, v))

        val rnd = java.util.Random(seed)
        var tries = 0
        var added = 0
        while (added < randomCount && tries < randomCount * 20 && out.size < MAX) {
            tries++
            val candidate: ByteArray = when (rnd.nextInt(5)) {
                0 -> shape.build(CLA[rnd.nextInt(CLA.size)], ins0, p10, p20, shape.data, shape.le)
                1 -> shape.build(cla0, INS[rnd.nextInt(INS.size)], p10, p20, shape.data, shape.le)
                2 -> if (rnd.nextBoolean())
                    shape.build(cla0, ins0, P1[rnd.nextInt(P1.size)], p20, shape.data, shape.le)
                else
                    shape.build(cla0, ins0, p10, P2[rnd.nextInt(P2.size)], shape.data, shape.le)
                3 -> shape.build(cla0, ins0, p10, p20, shape.data, LE[rnd.nextInt(LE.size)])
                else -> {
                    val extra = rnd.nextInt(1, 5)
                    val tail = ByteArray(extra) { rnd.nextInt(256).toByte() }
                    val mixed = (shape.data + tail).take(255).toByteArray()
                    shape.build(cla0, ins0, p10, p20, mixed, shape.le)
                }
            }
            val before = out.size
            add(candidate)
            if (out.size > before) added++
        }
        return out
    }
}
