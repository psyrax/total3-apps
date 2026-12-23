package cc.lab217.emvy

/**
 * Magnetic stripe (ISO/IEC 7813) and EMV Track 2 Equivalent (tag 57) parsers, ported from
 * EMVy's `emvy/core/track.py`.
 */
object Track {
    class Track1(
        val formatCode: String, val pan: String, val name: String,
        val expiry: String, val serviceCode: String, val discretionary: String, val raw: String,
    )

    class Track2(
        val pan: String, val expiry: String, val serviceCode: String,
        val discretionary: String, val raw: String,
    )

    class Track3(val pan: String, val discretionary: String, val raw: String)

    private fun stripSentinels(s: String): String = s.trim().trim(';', '%').substringBefore("?")

    fun parseTrack1(s: String): Track1? {
        var body = s.trim()
        if (body.startsWith("%")) body = body.substring(1)
        body = body.substringBefore("?")
        if (body.isEmpty() || (body[0] != 'B' && body[0] != 'A')) return null
        val fmt = body[0].toString()
        val parts = body.substring(1).split("^")
        if (parts.size < 3) return null
        val pan = parts[0].trim()
        if (pan.isEmpty() || !pan.all { it.isDigit() }) return null
        val name = parts[1].trim()
        val tail = parts[2]
        val expiry = tail.take(4)
        val service = if (tail.length >= 7) tail.substring(4, 7) else tail.drop(4)
        val discretionary = if (tail.length > 7) tail.substring(7) else ""
        return Track1(fmt, pan, name, expiry, service, discretionary, s.trim())
    }

    private val TRACK2_RX = Regex("^(\\d+)[=D](\\d{0,4})(\\d{0,3})(.*)$")

    private fun splitTrack2Digits(digits: String): Track2? {
        val m = TRACK2_RX.matchEntire(digits) ?: return null
        val (pan, expiry, service, disc) = m.destructured
        return Track2(pan, expiry, service, disc.trimEnd('F'), digits)
    }

    fun parseTrack2(s: String): Track2? = splitTrack2Digits(stripSentinels(s))

    fun parseTrack2Emv(data: ByteArray): Track2? = splitTrack2Digits(Hex.of(data).uppercase())

    fun parseTrack3(s: String): Track3? {
        val body = stripSentinels(s)
        val m = Regex("^(\\d+)[=D](.*)$").matchEntire(body) ?: return null
        return Track3(m.groupValues[1], m.groupValues[2], s.trim())
    }

    /** Classic Luhn check digit validation. */
    fun luhn(pan: String): Boolean {
        val d = pan.filter { it.isDigit() }
        if (d.isEmpty()) return false
        var sum = 0
        for ((i, c) in d.reversed().withIndex()) {
            val n = c - '0'
            sum += if (i % 2 == 1) (n * 2).let { if (it > 9) it - 9 else it } else n
        }
        return sum % 10 == 0
    }

    /** Human reading of the ISO 7813 service code (3 digits). */
    fun serviceCodeText(sc: String): String {
        if (sc.length < 3 || !sc.all { it.isDigit() }) return ""
        val d1 = sc[0]
        val d2 = sc[1]
        val d3 = sc[2]
        val interchange = when (d1) {
            '1' -> "internacional"
            '2' -> "internacional + chip"
            '5' -> "nacional"
            '6' -> "nacional + chip"
            '7' -> "nacional privada + chip"
            '9' -> "prueba"
            else -> "desconocido"
        }
        val auth = when (d2) {
            '0' -> "autorización normal"
            '2' -> "solo bienes/servicios"
            '4' -> "solo cajero/efectivo"
            else -> "desconocido"
        }
        val svc = when (d3) {
            '0' -> "PIN requerido"
            '1' -> "sin restricciones"
            '2' -> "solo bienes/servicios"
            '3' -> "cajero/efectivo"
            '4' -> "efectivo"
            else -> "desconocido"
        }
        val chip = d1 == '2' || d1 == '6' || d1 == '7'
        return "$interchange · $auth · $svc" + if (chip) "" else " · SIN chip declarado"
    }
}
