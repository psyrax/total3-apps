package cc.lab217.emvy

/**
 * NFC Forum Type 4 Tag (NDEF over ISO-DEP): reads the capability container and the NDEF message
 * (SELECT AID D2760000850101, READ BINARY) and decodes the NDEF records (URI, Text, MIME,
 * external). Blobs are stored as `NDEF:...` in the capture so [fromBlobs] can rebuild the view.
 */
object Ndef {
    const val AID = "D2760000850101"
    const val PREFIX = "NDEF:"

    private val URI_PREFIX = arrayOf(
        "", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:",
        "ftp://anonymous:anonymous@", "ftp://ftp.", "ftps://", "sftp://", "smb://", "nfs://",
        "ftp://", "dav://", "news:", "telnet://", "imap:", "rtsp://", "urn:", "pop:", "sip:",
        "sips:", "tftp:", "btspp://", "btl2cap://", "btgoep://", "tcpobex://", "irdaobex://",
        "file://", "urn:epc:id:", "urn:epc:tag:", "urn:epc:pat:", "urn:epc:raw:", "urn:epc:",
        "urn:nfc:",
    )

    class Record(val tnf: Int, val type: String, val payload: ByteArray, val summary: String)

    class Result(val cc: ByteArray?, val raw: ByteArray, val records: List<Record>, val note: String) {
        /** Human-readable one-liner for the given record. */
        fun lines(): List<String> = records.map { "${tnfName(it.tnf)} / ${it.type.ifEmpty { "-" }} → ${it.summary}" }
    }

    fun tnfName(tnf: Int): String = when (tnf) {
        0x00 -> "vacío"
        0x01 -> "well-known"
        0x02 -> "MIME"
        0x03 -> "URI absoluta"
        0x04 -> "externa"
        0x05 -> "desconocida"
        0x06 -> "inalterable"
        0x07 -> "reservada"
        else -> "TNF $tnf"
    }

    // ------------------------------------------------------------------------------ parsing

    /** Parses an NDEF message (concatenated records) into records with a readable summary. */
    fun parseRecords(msg: ByteArray): List<Record> {
        val out = ArrayList<Record>()
        var i = 0
        while (i + 3 <= msg.size) {
            val header = msg[i].toInt() and 0xFF
            val me = header and 0x40 != 0
            val cf = header and 0x20 != 0
            val sr = header and 0x10 != 0
            val il = header and 0x08 != 0
            val tnf = header and 0x07
            i++
            if (cf || i >= msg.size) break
            val typeLen = msg[i].toInt() and 0xFF; i++
            val payloadLen: Long = if (sr) {
                if (i >= msg.size) break
                (msg[i].toInt() and 0xFF).toLong().also { i++ }
            } else {
                if (i + 4 > msg.size) break
                (((msg[i].toLong() and 0xFF) shl 24) or ((msg[i + 1].toLong() and 0xFF) shl 16) or
                    ((msg[i + 2].toLong() and 0xFF) shl 8) or (msg[i + 3].toLong() and 0xFF)).also { i += 4 }
            }
            val idLen = if (il) {
                if (i >= msg.size) break
                (msg[i].toInt() and 0xFF).also { i++ }
            } else 0
            if (i + typeLen > msg.size) break
            val type = String(msg, i, typeLen, Charsets.ISO_8859_1); i += typeLen
            if (i + idLen > msg.size) break
            i += idLen
            if (payloadLen < 0 || i + payloadLen > msg.size) break
            val payload = msg.copyOfRange(i, i + payloadLen.toInt())
            i += payloadLen.toInt()
            out.add(Record(tnf, type, payload, summarize(tnf, type, payload)))
            if (me) break
        }
        return out
    }

    fun summarize(tnf: Int, type: String, payload: ByteArray): String {
        fun text(bytes: ByteArray): String = String(bytes, Charsets.UTF_8)
        return when {
            tnf == 0x01 && type == "U" && payload.isNotEmpty() -> {
                val code = payload[0].toInt() and 0xFF
                (URI_PREFIX.getOrNull(code) ?: "?${code}:") + text(payload.copyOfRange(1, payload.size))
            }
            tnf == 0x01 && type == "T" && payload.isNotEmpty() -> {
                val status = payload[0].toInt() and 0xFF
                val langLen = status and 0x3F
                val utf16 = status and 0x80 != 0
                val start = 1 + langLen
                if (start <= payload.size) {
                    val charset = if (utf16) Charsets.UTF_16 else Charsets.UTF_8
                    val lang = String(payload, 1, minOf(langLen, payload.size - 1), Charsets.US_ASCII)
                    "[$lang] " + String(payload, start, payload.size - start, charset)
                } else Hex.of(payload).take(80)
            }
            tnf == 0x02 -> String(payload, Charsets.UTF_8).take(200)
            tnf == 0x01 && type == "Sp" -> {
                val b = payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                "Smart Poster (URI=${b and 1}, tamaño=${(b shr 1) and 0x3F}; meta NDEF embebido)"
            }
            tnf == 0x04 -> Hex.printable(payload).take(160).ifEmpty { Hex.of(payload).take(160) }
            else -> Hex.printable(payload).take(160).ifEmpty { Hex.of(payload).take(160) }
        }
    }

    // ------------------------------------------------------------------------------ reading

    /** Reads CC + NDEF from an open card; null when the card has no Type 4 NDEF application. */
    fun probe(send: Transceiver): List<Search.Blob>? {
        val sel = try {
            send.send(Apdu(0x00, 0xA4, 0x04, 0x00, Hex.bytes(AID), le = 0x00))
        } catch (_: Exception) {
            return null
        }
        if (!sel.ok) return null
        val out = ArrayList<Search.Blob>()
        // Capability container: file E103 (SELECT by FID), then READ BINARY from offset 0
        val selCc = send.send(Hex.bytes("00A4000C02E103"))
        if (!selCc.ok) {
            out.add(Search.Blob("${PREFIX}ERROR", Hex.of(selCc.full())))
            return out
        }
        val cc = send.send(Hex.bytes("00B0000000"))
        if (!cc.ok || cc.data.size < 7) {
            out.add(Search.Blob("${PREFIX}ERROR", Hex.of(cc.full())))
            return out
        }
        out.add(Search.Blob("${PREFIX}CC", Hex.of(cc.data)))
        val ndefFile = ndefFileFromCc(cc.data) ?: return out
        val selN = send.send(Hex.bytes("00A4000C02" + ndefFile))
        if (!selN.ok) {
            out.add(Search.Blob("${PREFIX}ERROR", Hex.of(selN.full())))
            return out
        }
        val lenRsp = send.send(Hex.bytes("00B0000002"))
        if (!lenRsp.ok || lenRsp.data.size < 2) {
            out.add(Search.Blob("${PREFIX}ERROR", Hex.of(lenRsp.full())))
            return out
        }
        val nlen = ((lenRsp.data[0].toInt() and 0xFF) shl 8) or (lenRsp.data[1].toInt() and 0xFF)
        if (nlen == 0) {
            out.add(Search.Blob("${PREFIX}RAW", ""))
            return out
        }
        val chunks = java.io.ByteArrayOutputStream()
        var off = 2
        var left = nlen
        while (left > 0) {
            val n = minOf(left, 0x7F)
            val cmd = "00B0%02X%02X%02X".format((off shr 8) and 0xFF, off and 0xFF, n)
            val r = send.send(Hex.bytes(cmd))
            if (!r.ok || r.data.isEmpty()) break
            chunks.write(r.data)
            off += r.data.size
            left -= r.data.size
        }
        out.add(Search.Blob("${PREFIX}RAW", Hex.of(chunks.toByteArray())))
        return out
    }

    /** CC: CCLEN(2) ver(1) MLe(2) MLc(2) then TLVs; tag 04 = NDEF file control (FID hi, lo, ...). */
    fun ndefFileFromCc(cc: ByteArray): String? {
        if (cc.size < 7) return null
        var i = 7
        while (i + 2 <= cc.size) {
            val tag = cc[i].toInt() and 0xFF
            val len = cc[i + 1].toInt() and 0xFF
            i += 2
            if (i + len > cc.size) return null
            if (tag == 0x04 && len >= 6) return "%02X%02X".format(cc[i], cc[i + 1])
            i += len
        }
        return null
    }

    fun fromBlobs(blobs: List<Search.Blob>): Result? {
        val raw = blobs.firstOrNull { it.source == "${PREFIX}RAW" }?.hex
        val cc = blobs.firstOrNull { it.source == "${PREFIX}CC" }?.hex?.let { Hex.bytesOrNull(it) }
        if (raw == null) return null
        val msg = if (raw.isEmpty()) ByteArray(0) else (Hex.bytesOrNull(raw) ?: return null)
        val err = blobs.firstOrNull { it.source == "${PREFIX}ERROR" }?.hex
        val note = when {
            err != null -> "error leyendo: ${err.takeLast(4)}"
            msg.isEmpty() -> "mensaje NDEF vacío"
            else -> ""
        }
        return Result(cc, msg, parseRecords(msg), note)
    }
}
