package cc.lab217.emvy

/**
 * CVM List (tag 8E) decoding and risk notes, ported from EMVy's `emvy/core/cvm.py`.
 * Layout (EMV Book 3): 4 bytes Amount X + 4 bytes Amount Y + N rules of 2 bytes
 * (byte 1: bit 7 = apply next rule if this fails, bits 6..1 = CVM code; byte 2: condition).
 */
object Cvm {
    val CODES: Map<Int, String> = mapOf(
        0x00 to "Fallar procesamiento de CVM",
        0x01 to "PIN en claro verificado por el ICC (offline)",
        0x02 to "PIN cifrado verificado online",
        0x03 to "PIN en claro por ICC + firma",
        0x04 to "PIN cifrado verificado por el ICC (offline)",
        0x05 to "PIN cifrado por ICC + firma",
        0x1E to "Firma (papel)",
        0x1F to "Sin CVM requerido",
    )

    val CONDITIONS: Map<Int, String> = mapOf(
        0x00 to "Siempre",
        0x01 to "Si efectivo no atendido",
        0x02 to "Si no es (efectivo no atendido / manual / compra con cashback)",
        0x03 to "Si el terminal soporta el CVM",
        0x04 to "Si efectivo manual",
        0x05 to "Si compra con cashback",
        0x06 to "Si en moneda de la app y < X",
        0x07 to "Si en moneda de la app y > X",
        0x08 to "Si en moneda de la app y < Y",
        0x09 to "Si en moneda de la app y > Y",
    )

    class Rule(
        val code: Int, val codeName: String, val condition: Int, val conditionName: String,
        val applyNextIfFails: Boolean, val raw: String,
    )

    class CvmList(val amountX: Long, val amountY: Long, val rules: List<Rule>) {
        fun risks(): List<String> {
            val notes = ArrayList<String>()
            for (r in rules) {
                if (r.code == 0x1F) {
                    val cond = if (r.condition == 0x00) "siempre" else r.conditionName.lowercase()
                    notes.add("'Sin CVM requerido' presente (condición: $cond) → posible ausencia de verificación de titular")
                }
                if (r.code == 0x01 || r.code == 0x03) {
                    notes.add("PIN en claro (offline plaintext PIN) → el PIN viaja sin cifrar hacia la tarjeta")
                }
                if (r.code == 0x1E) {
                    notes.add("Firma como CVM → verificación débil (no criptográfica)")
                }
            }
            return notes.distinct()
        }
    }

    fun parseList(data: ByteArray): CvmList? {
        if (data.size < 8) return null
        val ax = u32(data, 0)
        val ay = u32(data, 4)
        val rules = ArrayList<Rule>()
        var i = 8
        while (i + 1 < data.size) {
            val b1 = data[i].toInt() and 0xFF
            val b2 = data[i + 1].toInt() and 0xFF
            val code = b1 and 0x3F
            rules.add(Rule(
                code = code,
                codeName = CODES[code] ?: "desconocido (0x%02X)".format(code),
                condition = b2,
                conditionName = CONDITIONS[b2] ?: "desconocida (0x%02X)".format(b2),
                applyNextIfFails = (b1 and 0x40) != 0,
                raw = "%02X%02X".format(b1, b2),
            ))
            i += 2
        }
        return CvmList(ax, ay, rules)
    }

    private fun u32(d: ByteArray, o: Int): Long =
        ((d[o].toLong() and 0xFF) shl 24) or ((d[o + 1].toLong() and 0xFF) shl 16) or
            ((d[o + 2].toLong() and 0xFF) shl 8) or (d[o + 3].toLong() and 0xFF)
}
