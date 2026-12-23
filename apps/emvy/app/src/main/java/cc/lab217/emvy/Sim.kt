package cc.lab217.emvy

import org.json.JSONArray
import org.json.JSONObject

/**
 * SIM / USIM reading through Lab Master's agent (`sim` op → rootd → SimHelper, root): subscriber
 * data from TelephonyManager plus the USIM files read over a logical channel (TS 31.102).
 * This file is the model, the JSON parsing and the pure decoders (swap-BCD, ICCID, IMSI with its
 * leading parity digit, MSISDN/ADN records, LOCI, PLMN lists, language list, GSM 7-bit text).
 */
object Sim {
    class Info(
        val state: Int, val stateName: String, val iccid: String, val imsi: String, val number: String,
        val operator: String, val operatorName: String, val country: String, val networkCountry: String,
        val cards: List<Pair<Int, String>>, val subs: List<String>,
    )

    class FileData(
        val fid: String, val name: String, val kind: String, val dataHex: String,
        val records: List<String>, val fcp: String,
    )

    class AidProbe(val aid: String, val name: String, val open: Boolean, val status: Int)

    class Dump(
        val info: Info?, val files: List<FileData>, val mf: List<FileData>,
        val aids: List<AidProbe>, val usimError: String?,
    ) {
        val allFiles: List<FileData> get() = mf + files
    }

    fun parseInfo(o: JSONObject?): Info? {
        o ?: return null
        val cards = ArrayList<Pair<Int, String>>()
        o.optJSONArray("cards")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { cards.add(it.optInt("slot") to it.optString("iccid")) }
        }
        val subs = ArrayList<String>()
        o.optJSONArray("subs")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { s ->
                subs.add("sub ${s.optInt("subId")} · slot ${s.optInt("slot")} · ${s.optString("carrier")} · ${s.optString("country")}")
            }
        }
        return Info(
            state = o.optInt("state"), stateName = o.optString("stateName"),
            iccid = o.optString("iccid"), imsi = o.optString("imsi"), number = o.optString("number"),
            operator = o.optString("operator"), operatorName = o.optString("operatorName"),
            country = o.optString("country"), networkCountry = o.optString("networkCountry"),
            cards = cards, subs = subs,
        )
    }

    private fun parseFiles(arr: JSONArray?): List<FileData> {
        val out = ArrayList<FileData>()
        arr ?: return out
        for (i in 0 until arr.length()) {
            val f = arr.optJSONObject(i) ?: continue
            val recs = ArrayList<String>()
            f.optJSONArray("records")?.let { r -> for (k in 0 until r.length()) recs.add(r.optString(k)) }
            out.add(FileData(f.optString("fid").uppercase(), f.optString("name"), f.optString("kind"),
                f.optString("data").uppercase(), recs, f.optString("fcp")))
        }
        return out
    }

    private fun parseAids(arr: JSONArray?): List<AidProbe> {
        val out = ArrayList<AidProbe>()
        arr ?: return out
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            out.add(AidProbe(a.optString("aid").uppercase(), a.optString("name"), a.optBoolean("open"), a.optInt("status", -1)))
        }
        return out
    }

    fun parseInfoResponse(o: JSONObject): Info? = parseInfo(o.optJSONObject("info"))

    fun parseAidsResponse(o: JSONObject): List<AidProbe> = parseAids(o.optJSONArray("aids"))

    fun parseReadResponse(o: JSONObject): FileData? {
        val f = o.optJSONObject("file") ?: return null
        return parseFiles(JSONArray().put(f)).firstOrNull()
    }

    fun parseDump(o: JSONObject): Dump {
        val usim = o.optJSONObject("usim")
        return Dump(
            info = parseInfo(o.optJSONObject("info")),
            files = parseFiles(usim?.optJSONArray("files")),
            mf = parseFiles(usim?.optJSONArray("mf")),
            aids = parseAids(o.optJSONArray("aids")),
            usimError = usim?.optString("error")?.takeIf { it.isNotEmpty() },
        )
    }

    // ------------------------------------------------------------------------------ decoders

    /** Nibble-swapped BCD -> digits (low nibble first, the 3GPP/ISO convention). */
    fun swapBcd(hex: String): String {
        val h = hex.uppercase().filter { it in "0123456789ABCDEF" }
        val sb = StringBuilder()
        var i = 0
        while (i + 1 < h.length) {
            sb.append(h[i + 1]).append(h[i])
            i += 2
        }
        return sb.toString()
    }

    /** EF_ICCID (2FE2): 10 B swap-BCD -> 20 digits. */
    fun decodeIccid(hex: String): String = swapBcd(hex).trimEnd('F')

    /**
     * EF_IMSI (6F07): byte 0 is the length, then 8 B swap-BCD. Odd-length IMSIs are padded with a
     * leading '9' parity digit (seen on the lab SIM) or a trailing 'F' depending on the card.
     */
    fun decodeImsi(hex: String): String {
        val b = Hex.bytesOrNull(hex) ?: return ""
        if (b.size < 2) return ""
        val len = b[0].toInt() and 0xFF
        val body = if (len in 1..(b.size - 1)) b.copyOfRange(1, 1 + len) else b.copyOfRange(1, b.size)
        var s = swapBcd(Hex.of(body))
        if (s.endsWith("F")) s = s.dropLast(1)
        if (s.length == 16 && s[0] == '9') s = s.substring(1)
        return s
    }

    /** "334 050" (MCC + MNC) from the 3-byte PLMN encoding of TS 24.008. */
    fun decodePlmn(b: ByteArray, off: Int): String {
        if (off + 3 > b.size) return "?"
        val b1 = b[off].toInt() and 0xFF
        val b2 = b[off + 1].toInt() and 0xFF
        val b3 = b[off + 2].toInt() and 0xFF
        val mcc = "%d%d%d".format(b1 and 0xF, b1 shr 4, b2 and 0xF)
        val m1 = b3 and 0xF
        val m2 = b3 shr 4
        val m3 = b2 shr 4
        val mnc = if (m3 and 0xF == 0xF) "%d%d".format(m1, m2) else "%d%d%d".format(m1, m2, m3)
        return "$mcc $mnc"
    }

    /** Records of a PLMN selector (HPLMNwAcT / OPLMNwAcT / PLMNwAcT / FPLMN): PLMN 3 B + AcT 2 B. */
    fun decodePlmnList(hex: String, withAct: Boolean = true): List<String> {
        val b = Hex.bytesOrNull(hex) ?: return emptyList()
        val step = if (withAct) 5 else 3
        val out = ArrayList<String>()
        var i = 0
        while (i + step <= b.size) {
            val chunk = b.copyOfRange(i, i + step)
            if (chunk.all { (it.toInt() and 0xFF) == 0xFF } || chunk.all { (it.toInt() and 0xFF) == 0x00 }) { i += step; continue }
            val plmn = decodePlmn(b, i)
            val act = if (withAct) "  AcT %04X".format(((b[i + 3].toInt() and 0xFF) shl 8) or (b[i + 4].toInt() and 0xFF)) else ""
            out.add(plmn + act)
            i += step
        }
        return out
    }

    /** EF_LOCI (6F7E): TMSI(4), LAI MCC/MNC(3), TMSI time(1), update status(1), LAC(2). */
    fun decodeLoci(hex: String): String {
        val b = Hex.bytesOrNull(hex) ?: return ""
        if (b.size < 11) return ""
        val tmsi = Hex.of(b.copyOfRange(0, 4))
        val plmn = decodePlmn(b, 4)
        val lac = "%04X".format(((b[9].toInt() and 0xFF) shl 8) or (b[10].toInt() and 0xFF))
        val status = b[8].toInt() and 0xFF
        val statusText = when (status) {
            0 -> "actualizada"
            1 -> "no actualizada"
            2 -> "roaming no permitido"
            3 -> "área no permitida"
            5 -> "PLMN no permitida"
            else -> "0x%02X".format(status)
        }
        return "TMSI $tmsi · LAI $plmn · LAC $lac · estado: $statusText"
    }

    /**
     * USIM record with a phone number (EF_MSISDN 6F40, EF_ADN 6F3A): finds the pair
     * (length-in-bytes, TON/NPI) and decodes the swap-BCD digits after it.
     */
    fun decodeNumberRecord(hex: String): Pair<String, String>? {
        val b = Hex.bytesOrNull(hex) ?: return null
        for (i in 0 until b.size - 2) {
            val len = b[i].toInt() and 0xFF
            val ton = b[i + 1].toInt() and 0xFF
            if (len !in 1..20 || i + 2 + len > b.size) continue
            if ((ton and 0xF0) != 0x80 && (ton and 0xF0) != 0x90 && (ton and 0xF0) != 0xA0) continue
            val digits = swapBcd(Hex.of(b.copyOfRange(i + 2, i + 2 + len))).trimEnd('F')
            if (digits.length >= 4 && digits.all { it.isDigit() }) {
                val tonName = when (ton) {
                    0x81 -> "internacional"
                    0x91 -> "internacional (ISDN)"
                    0xA1 -> "nacional (ISDN)"
                    else -> "TON/NPI %02X".format(ton)
                }
                return digits to tonName
            }
        }
        return null
    }

    /** EF_ADN (6F3A): optional alpha identifier before the TON/NPI pair (printable ASCII or GSM 7-bit). */
    fun decodeAdn(hex: String): Pair<String, String>? {
        val b = Hex.bytesOrNull(hex) ?: return null
        val num = decodeNumberRecord(hex) ?: return null
        // alpha: leading bytes before the number; printable ASCII when it looks like text
        val txt = Hex.text(b.copyOfRange(0, minOf(14, b.size))).trim()
        val name = if (txt.isNotEmpty() && txt.all { it.code in 0x20..0x7E }) txt else ""
        return name to num.first
    }

    /** EF_LI (6F05): language pairs coded in GSM 7-bit default alphabet ("es en pt fr"). */
    fun decodeLanguages(hex: String): String {
        val b = Hex.bytesOrNull(hex) ?: return ""
        val out = ArrayList<String>()
        var i = 0
        while (i + 1 < b.size) {
            if ((b[i].toInt() and 0xFF) == 0xFF && (b[i + 1].toInt() and 0xFF) == 0xFF) break
            if ((b[i].toInt() and 0xFF) == 0xFF || (b[i + 1].toInt() and 0xFF) == 0xFF) break
            val a = gsm7Char(b[i].toInt() and 0x7F)
            val c = gsm7Char(b[i + 1].toInt() and 0x7F)
            if (a != null && c != null) out.add("$a$c")
            i += 2
        }
        return out.joinToString(" ")
    }

    /** EF_SPN (6F46): display condition byte + SPN text (GSM 7-bit / ASCII). */
    fun decodeSpn(hex: String): String {
        val b = Hex.bytesOrNull(hex) ?: return ""
        if (b.size < 2) return ""
        val cond = b[0].toInt() and 0xFF
        val text = gsm7Text(b.copyOfRange(1, b.size))
        return "\"$text\" (display $cond)"
    }

    private const val GSM7_BASIC =
        "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ\u001BÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"

    fun gsm7Char(code: Int): Char? {
        if (code == 0x1B) return ' '
        return GSM7_BASIC.getOrNull(code)
    }

    fun gsm7Text(b: ByteArray): String {
        val sb = StringBuilder()
        for (x in b) {
            val c = x.toInt() and 0xFF
            if (c == 0xFF) break
            gsm7Char(c and 0x7F)?.let { sb.append(it) }
        }
        return sb.toString().trim()
    }

    /** One-line decode for a USIM file (raw hex stays visible in the file block). */
    fun describe(f: FileData): String {
        return when (f.fid) {
            "2FE2" -> "ICCID " + decodeIccid(f.dataHex)
            "6F07" -> "IMSI " + decodeImsi(f.dataHex)
            "6F05" -> "idiomas " + decodeLanguages(f.dataHex)
            "6F7E" -> decodeLoci(f.dataHex)
            "6F61", "6F62", "6F63" -> decodePlmnList(f.dataHex).joinToString(" · ")
            "6F7B" -> decodePlmnList(f.dataHex, withAct = false).joinToString(" · ").let { if (it.isEmpty()) "(vacío)" else "prohibidas: $it" }
            "6F46" -> decodeSpn(f.dataHex)
            "6F40" -> f.records.mapNotNull { rec -> decodeNumberRecord(rec)?.first }.joinToString("\n").ifEmpty { "(ninguno)" }
            "6F3A", "6F3B", "6F49" -> f.records.mapNotNull { rec ->
                val n = decodeAdn(rec)
                n?.let { if (it.first.isNotEmpty()) "${it.first}: ${it.second}" else it.second }
            }.filter { it.isNotEmpty() }.joinToString("\n").ifEmpty { "(ninguno)" }
            "6F3C" -> f.records.count { !it.all { c -> c == 'F' } }.let { "$it SMS ocupados de ${f.records.size} registros" }
            "6F31" -> f.dataHex.trimStart('0').toIntOrNull(16)?.let { "periodo de búsqueda HPLMN: $it (x6 min)" } ?: ""
            "6F78" -> f.dataHex
            else -> ""
        }
    }

    /** "READ <fid>" argument validation: 4 hex digits. */
    fun normFid(text: String): String? {
        val h = text.uppercase().filter { it in "0123456789ABCDEF" }
        return if (h.length == 4) h else null
    }
}
