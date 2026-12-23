package cc.lab217.emvy

import java.time.LocalDate

/**
 * Calypso / CDMX mobility card (TISC, Rev 3) reader over ISO 14443-B APDUs, plus the decoders for
 * its Stored Value data: SV Get (debit/reload), the 1014/1015 logs and the timestamps.
 * Read-only: the card lets anyone read its balance and last movements; writing needs the
 * operator SAM (out of scope).
 *
 * The probe stores what it reads as `CALYPSO:...` blobs in the capture, so a saved capture can be
 * re-rendered offline with [fromBlobs] ([report]).
 */
object Calypso {
    class App(val name: String, val aidHex: String, val use: String)

    val APPS: List<App> = listOf(
        App("1TIC.ICA", "315449432E494341", "Ticketing: contratos, contadores, log"),
        App("0ETP.ICA", "304554502E494341", "Stored Value: saldo y movimientos"),
        App("3MTR.ICA", "334D54522E494341", "Master: ITP-ID"),
    )

    /** SFI per app that carry files (from the real-card sweep). */
    val SFIS: Map<String, List<Int>> = mapOf(
        "1TIC.ICA" to listOf(4, 7, 8, 9, 16, 23, 25, 29, 30),
        "0ETP.ICA" to listOf(20, 21, 14, 15),
        "3MTR.ICA" to listOf(2, 3, 4),
    )

    val SFI_NAMES: Map<Pair<String, Int>, String> = mapOf(
        ("1TIC.ICA" to 7) to "2001 Env/Holder",
        ("1TIC.ICA" to 8) to "2010 Event log",
        ("1TIC.ICA" to 9) to "2020 Contratos",
        ("1TIC.ICA" to 4) to "2004 AID app",
        ("0ETP.ICA" to 20) to "1014 log de carga",
        ("0ETP.ICA" to 21) to "1015 log de débito",
        ("0ETP.ICA" to 14) to "1014 log de carga",
        ("0ETP.ICA" to 15) to "1015 log de débito",
        ("3MTR.ICA" to 2) to "0002 ICC serial",
        ("3MTR.ICA" to 4) to "3F04 ITP-ID",
    )

    const val PREFIX = "CALYPSO:"

    // ------------------------------------------------------------------------------ reading

    /**
     * Probes the three Calypso applications on an open contactless card and returns the blobs to
     * keep (records by SFI, SV Get, FCI). Never throws: a card without Calypso just yields nothing.
     */
    fun probe(send: Transceiver): List<Search.Blob> {
        val out = ArrayList<Search.Blob>()
        for (app in APPS) {
            val sel = try {
                send.send(Apdu(0x00, 0xA4, 0x04, 0x00, Hex.bytes(app.aidHex), le = 0x00))
            } catch (_: Exception) {
                continue
            }
            if (!sel.ok) continue
            if (sel.data.isNotEmpty()) {
                val fci = TlvCodec.parse(sel.data)
                fci.firstNotNullOfOrNull { it.find("C7") }?.let { out.add(Search.Blob("$PREFIX${app.name}:SERIAL", Hex.of(it.value))) }
                out.add(Search.Blob("$PREFIX${app.name}:FCI", Hex.of(sel.data)))
            }
            if (app.name == "0ETP.ICA") {
                val debit = try { send.send(Hex.bytes("007C00091E")) } catch (_: Exception) { null }
                if (debit != null && debit.ok && debit.data.isNotEmpty()) out.add(Search.Blob("${PREFIX}SV:DEBIT", Hex.of(debit.data)))
                val reload = try { send.send(Hex.bytes("007C000721")) } catch (_: Exception) { null }
                if (reload != null && reload.ok && reload.data.isNotEmpty()) out.add(Search.Blob("${PREFIX}SV:RELOAD", Hex.of(reload.data)))
            }
            for (sfi in SFIS[app.name].orEmpty()) {
                var got = 0
                for (rec in 1..8) {
                    val r = try {
                        send.send(Apdu(0x00, 0xB2, rec, (sfi shl 3) or 0x04, le = 0x1D))
                    } catch (_: Exception) {
                        break
                    }
                    if (r.ok && r.data.isNotEmpty()) {
                        out.add(Search.Blob("$PREFIX${app.name}:SFI%02X:R%02d".format(sfi, rec), Hex.of(r.data)))
                        got++
                    } else {
                        if (rec == 1 && r.sw != 0x6A83 && r.sw != 0x6A82) {
                            // e.g. 6982 on 3MTR/0003: exists but needs a secure session (operator SAM)
                            out.add(Search.Blob("$PREFIX${app.name}:SFI%02X:SW".format(sfi), r.swHex))
                        }
                        break
                    }
                }
                if (got == 0) continue
            }
        }
        return out
    }

    // ------------------------------------------------------------------------------ model

    class File(val app: String, val sfi: Int, val records: List<Pair<Int, ByteArray>>, val blockedSw: String?) {
        val label: String get() = SFI_NAMES[app to sfi] ?: "SFI %02d".format(sfi)
    }

    class SvDebit(
        val kvc: String, val svTnum: Int, val challenge: String, val balance: Long?,
        val amount: Int?, val date: String?, val time: String?, val debitKvc: String,
        val samId: String, val samTnum: Int, val debitBalance: Long?, val debitTnum: Int,
    )

    class SvReload(
        val kvc: String, val svTnum: Int, val balance: Long?, val date: String?, val time: String?,
        val loadKvc: String, val loadBalance: Long?, val loadAmount: Long?, val samId: String,
        val samTnum: Int, val loadTnum: Int,
    )

    class LogLoad(
        val date: String, val time: String, val amount: Long?, val balance: Long?,
        val kvc: String, val samId: String, val svTnum: Int,
    )

    class LogDebit(
        val amount: Int, val date: String, val time: String, val kvc: String, val samId: String,
        val balance: Long?, val svTnum: Int,
    )

    class Result(
        val serials: Map<String, String>,
        val files: List<File>,
        val svDebit: SvDebit?,
        val svReload: SvReload?,
    ) {
        val isEmpty: Boolean get() = serials.isEmpty() && files.isEmpty() && svDebit == null && svReload == null
    }

    /** Rebuilds the Calypso view from a capture's blobs (read-time or re-opened from disk). */
    fun fromBlobs(blobs: List<Search.Blob>): Result? {
        val cal = blobs.filter { it.source.startsWith(PREFIX) }
        if (cal.isEmpty()) return null
        val serials = LinkedHashMap<String, String>()
        val filesByKey = LinkedHashMap<Pair<String, Int>, MutableList<Pair<Int, ByteArray>>>()
        val blocked = LinkedHashMap<Pair<String, Int>, String>()
        var debit: ByteArray? = null
        var reload: ByteArray? = null
        for (b in cal) {
            val rest = b.source.removePrefix(PREFIX)
            val parts = rest.split(":")
            val value = Hex.bytesOrNull(b.hex) ?: continue
            when {
                parts.size == 2 && parts[1] == "SERIAL" -> serials[parts[0]] = Hex.of(value)
                parts.size == 2 && parts[0] == "SV" && parts[1] == "DEBIT" -> debit = value
                parts.size == 2 && parts[0] == "SV" && parts[1] == "RELOAD" -> reload = value
                parts.size == 3 && parts[1].startsWith("SFI") -> {
                    val sfi = parts[1].removePrefix("SFI").toIntOrNull(16) ?: continue
                    when {
                        parts[2].startsWith("R") -> {
                            val rec = parts[2].removePrefix("R").toIntOrNull() ?: continue
                            filesByKey.getOrPut(parts[0] to sfi) { ArrayList() }.add(rec to value)
                        }
                        parts[2] == "SW" -> blocked[parts[0] to sfi] = Hex.of(value)
                    }
                }
            }
        }
        val files = ArrayList<File>()
        for ((key, recs) in filesByKey) files.add(File(key.first, key.second, recs.sortedBy { it.first }, blocked[key]))
        for ((key, sw) in blocked) if (key !in filesByKey) files.add(File(key.first, key.second, emptyList(), sw))
        return Result(serials, files.sortedWith(compareBy({ it.app }, { it.sfi })), debit?.let { decodeSvDebit(it) }, reload?.let { decodeSvReload(it) })
    }

    // ------------------------------------------------------------------------------ decoders

    private fun u16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun i16(b: ByteArray, o: Int): Int = u16(b, o).toShort().toInt()

    private fun s24(b: ByteArray, o: Int): Long {
        val v = ((b[o].toInt() and 0xFF) shl 16) or ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o + 2].toInt() and 0xFF)
        return if (v and 0x800000 != 0) (v - 0x1000000).toLong() else v.toLong()
    }

    private fun hex(b: ByteArray, from: Int, to: Int): String = Hex.of(b.copyOfRange(from, to))

    /** Days since 1997-01-01 -> yyyy-MM-dd (log/SV date fields). */
    fun calypsoDate(days: Int): String = try {
        LocalDate.of(1997, 1, 1).plusDays(days.toLong()).toString()
    } catch (_: Exception) { "día $days" }

    /** Minutes of the day -> HH:MM (log/SV time fields). */
    fun calypsoTime(minutes: Int): String = "%02d:%02d".format((minutes / 60) % 24, minutes % 60)

    /** Seconds since 1997-01-01 00:00 (2010 event log) -> "yyyy-MM-dd HH:mm:ss". */
    fun calypsoStamp(seconds: Long): String = try {
        val t = LocalDate.of(1997, 1, 1).atStartOfDay().plusSeconds(seconds)
        "%s %02d:%02d:%02d".format(t.toLocalDate().toString(), t.hour, t.minute, t.second)
    } catch (_: Exception) { "t=$seconds" }

    /** SV amounts are centavos of MXN (001388 = 5000 = $50.00). */
    fun cents(v: Long): String {
        val sign = if (v < 0) "−" else ""
        val a = kotlin.math.abs(v)
        return "%s\$%d.%02d".format(sign, a / 100, a % 100)
    }

    fun decodeSvDebit(b: ByteArray): SvDebit? {
        if (b.size < 30) return null
        return SvDebit(
            kvc = hex(b, 0, 1), svTnum = u16(b, 1), challenge = hex(b, 6, 8),
            balance = s24(b, 8), amount = i16(b, 11),
            date = calypsoDate(u16(b, 13)), time = calypsoTime(u16(b, 15)),
            debitKvc = hex(b, 17, 18), samId = hex(b, 18, 22), samTnum = ((b[22].toInt() and 0xFF) shl 16) or u16(b, 23),
            debitBalance = s24(b, 25), debitTnum = u16(b, 28),
        )
    }

    fun decodeSvReload(b: ByteArray): SvReload? {
        if (b.size < 33) return null
        return SvReload(
            kvc = hex(b, 0, 1), svTnum = u16(b, 1), balance = s24(b, 8),
            date = calypsoDate(u16(b, 11)), time = calypsoTime(u16(b, 22)),
            loadKvc = hex(b, 14, 15), loadBalance = s24(b, 16), loadAmount = s24(b, 19),
            samId = hex(b, 24, 28), samTnum = ((b[28].toInt() and 0xFF) shl 16) or u16(b, 29), loadTnum = u16(b, 31),
        )
    }

    /** 1014 load-log record (29 B): Date 0-1, KVC 3, Balance s24 @5, Amount s24 @8, Time 11-12, SAMID 13-16. */
    fun decodeLogLoad(b: ByteArray): LogLoad? {
        if (b.size < 22) return null
        return LogLoad(
            date = calypsoDate(u16(b, 0)), time = calypsoTime(u16(b, 11)),
            amount = s24(b, 8), balance = s24(b, 5),
            kvc = hex(b, 3, 4), samId = hex(b, 13, 17), svTnum = u16(b, 20),
        )
    }

    /** 1015 debit-log record (29 B): Amount i16 @0, Date 2-3, Time 4-5, KVC 6, SAMID 7-10, Balance s24 @14. */
    fun decodeLogDebit(b: ByteArray): LogDebit? {
        if (b.size < 19) return null
        return LogDebit(
            amount = i16(b, 0), date = calypsoDate(u16(b, 2)), time = calypsoTime(u16(b, 4)),
            kvc = hex(b, 6, 7), samId = hex(b, 7, 11), balance = s24(b, 14), svTnum = u16(b, 17),
        )
    }

    /** Picks the log layout from the record itself (1015 puts the date at offset 2, 1014 at offset 0). */
    class LogRecord(val record: Int, val load: LogLoad?, val debit: LogDebit?)

    fun decodeSfiLogs(file: File): List<LogRecord> {
        val out = ArrayList<LogRecord>()
        val isDebitFile = SFI_NAMES[file.app to file.sfi]?.contains("débito") == true
        val isLoadFile = SFI_NAMES[file.app to file.sfi]?.contains("carga") == true
        for ((rec, raw) in file.records) {
            if (raw.size < 22) continue
            val d0 = u16(raw, 0)
            val d2 = u16(raw, 2)
            val load: LogLoad?
            val debit: LogDebit?
            when {
                isLoadFile -> { load = decodeLogLoad(raw); debit = null }
                isDebitFile -> { load = null; debit = decodeLogDebit(raw) }
                d2 in 8000..15000 -> { load = null; debit = decodeLogDebit(raw) }
                d0 in 8000..15000 -> { load = decodeLogLoad(raw); debit = null }
                else -> { load = null; debit = null }
            }
            out.add(LogRecord(rec, load, debit))
        }
        return out
    }

    // ------------------------------------------------------------------------------ report

    /** Lines (heading, text) for the card screen. */
    fun report(r: Result): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        if (r.serials.isNotEmpty()) {
            out.add("SERIAL CALYPSO (FCI C7)" to r.serials.entries.joinToString("\n") { "${it.key}: ${it.value}" })
        }
        r.svReload?.let { s ->
            out.add("SV — última carga / saldo" to buildString {
                append("saldo  ${s.balance?.let { cents(it) } ?: "?"}   (${s.balance ?: "?"} centavos)\n")
                append("carga  ${s.loadAmount?.let { cents(it) } ?: "?"}  ${s.date ?: "?"} ${s.time ?: "?"}\n")
                append("saldo tras carga  ${s.loadBalance?.let { cents(it) } ?: "?"}\n")
                append("KVC ${s.kvc} / carga ${s.loadKvc} · TNum SV ${s.svTnum} · SAM ${s.samId} #${s.samTnum}")
            })
        }
        r.svDebit?.let { s ->
            out.add("SV — último débito" to buildString {
                append("saldo  ${s.balance?.let { cents(it) } ?: "?"}   (${s.balance ?: "?"} centavos)\n")
                if (s.amount != null) append("débito ${cents(s.amount.toLong())}  ${s.date ?: "?"} ${s.time ?: "?"}\n")
                append("saldo tras débito  ${s.debitBalance?.let { cents(it) } ?: "?"}\n")
                append("KVC ${s.kvc} / débito ${s.debitKvc} · TNum SV ${s.svTnum} · débito TNum ${s.debitTnum} · SAM ${s.samId} #${s.samTnum}")
            })
        }
        for (f in r.files) {
            val title = "${f.app} · SFI %02X · ${f.label}".format(f.sfi)
            if (f.records.isEmpty()) {
                out.add(title to ("bloqueado: ${f.blockedSw ?: "?"} " + (f.blockedSw?.let { ApduCommands.statusWord(it.substring(0, 2).toIntOrNull(16) ?: 0, it.substring(2, 4).toIntOrNull(16) ?: 0) } ?: "")))
                continue
            }
            val logLines = if (f.app == "0ETP.ICA") decodeSfiLogs(f).mapNotNull { row ->
                row.load?.let { l -> "R%d carga %s %s %s → saldo %s (TNum %d, SAM %s)".format(row.record, l.date, l.time, l.amount?.let { cents(it) } ?: "?", l.balance?.let { cents(it) } ?: "?", l.svTnum, l.samId) }
                    ?: row.debit?.let { d -> "R%d débito %s %s %s → saldo %s (TNum %d, SAM %s)".format(row.record, d.date, d.time, cents(d.amount.toLong()), d.balance?.let { cents(it) } ?: "?", d.svTnum, d.samId) }
            } else emptyList()
            val rawLines = f.records.joinToString("\n") { "R%02d  %s".format(it.first, Hex.of(it.second)) }
            val text = if (logLines.isNotEmpty()) logLines.joinToString("\n") + "\n\nraw:\n" + rawLines else rawLines
            out.add(title to text)
        }
        r.files.firstOrNull { f -> f.label.contains("Event log") && f.records.isNotEmpty() }?.let { f ->
            val stamps = f.records.flatMap { rec -> candidateStamps(rec.second) }
            if (stamps.isNotEmpty()) {
                out.add("${f.app} · 2010 (marcas de tiempo candidatas)" to stamps.joinToString("\n"))
            }
        }
        return out
    }

    /** The 2010 event log has no public layout; any 4-byte big-endian value that lands in a
     *  plausible range (2015..2035) is listed as a candidate timestamp (seconds since 1997-01-01). */
    fun candidateStamps(b: ByteArray): List<String> {
        val out = ArrayList<String>()
        for (i in 0..b.size - 4) {
            val v = ((b[i].toInt() and 0xFF).toLong() shl 24) or ((b[i + 1].toInt() and 0xFF).toLong() shl 16) or
                ((b[i + 2].toInt() and 0xFF).toLong() shl 8) or (b[i + 3].toInt() and 0xFF).toLong()
            // seconds from 1997-01-01: 2015 ~ 5.68e8, 2035 ~ 1.2e9
            if (v in 568_036_800L..1_198_368_000L) out.add("byte $i: ${calypsoStamp(v)}")
        }
        return out.distinct()
    }
}
