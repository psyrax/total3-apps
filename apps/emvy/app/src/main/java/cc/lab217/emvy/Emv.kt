package cc.lab217.emvy

import java.util.Calendar

/**
 * High level EMV exploration flow, ported from EMVy's `emvy/core/emv.py`: PSE/PPSE discovery,
 * AID brute force, SELECT, GPO (PDOL from the terminal profile), AFL record reading, GET DATA
 * sweep, transaction log and cardholder data extraction. Pure over a [Transceiver].
 */
object Emv {
    val TRANSCRIPT_KEY_PAD = "9F1E"

    /** Terminal values for DOLs (lab profile; it only needs the card to answer the GPO). */
    fun defaultProfile(): Map<String, ByteArray> {
        val now = Calendar.getInstance()
        val date = "%02d%02d%02d".format(now.get(Calendar.YEAR) % 100, now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH))
        val rnd = java.security.SecureRandom().let { r -> ByteArray(4).also { r.nextBytes(it) } }
        return linkedMapOf(
            "9F02" to Hex.bytes("000000000100"), // Amount authorised = 1.00
            "9F03" to Hex.bytes("000000000000"), // Amount other
            "9F1A" to Hex.bytes("0484"),          // Terminal country (484 = MX)
            "5F2A" to Hex.bytes("0484"),          // Transaction currency (MXN)
            "95" to Hex.bytes("0000000000"),      // TVR
            "9A" to Hex.bytes(date),              // Transaction date YYMMDD
            "9C" to Hex.bytes("00"),              // Transaction type = compra
            "9F37" to rnd,                        // Unpredictable Number
            "9F35" to Hex.bytes("22"),            // Terminal type
            "9F33" to Hex.bytes("E0F8C8"),        // Terminal capabilities
            "9F40" to Hex.bytes("F000F0A001"),    // Additional terminal capabilities
            "9F1E" to "EMVyCTRL".toByteArray(Charsets.US_ASCII),
            "9F66" to Hex.bytes("36000000"),      // TTQ (contactless)
            "9F4E" to "EMVy CTF Terminal".toByteArray(Charsets.US_ASCII),
            "9F15" to Hex.bytes("0000"),          // MCC
            "9F16" to "EMVyCTFMERCHANT ".toByteArray(Charsets.US_ASCII),
            "9F1C" to "EMVy0001".toByteArray(Charsets.US_ASCII),
            "9F21" to Hex.bytes("120000"),        // Transaction time
            "9F41" to Hex.bytes("00000001"),      // Transaction sequence counter
        )
    }

    class AppRecord(
        val sfi: Int,
        val record: Int,
        val raw: ByteArray,
        val tlvs: List<Tlv> = TlvCodec.parse(raw),
    )

    class Application(
        val aid: String,
        val label: String = "",
        val scheme: String = Aids.ridScheme(aid),
        val source: String = "",
        val priority: Int? = null,
        val fci: List<Tlv>? = null,
        val aip: ByteArray? = null,
        val afl: ByteArray? = null,
        val records: List<AppRecord> = emptyList(),
        val dataObjects: Map<String, ByteArray> = emptyMap(),
        val gpoTlvs: List<Tlv>? = null,
    ) {
        fun allTlvs(): List<Tlv> {
            val out = ArrayList<Tlv>()
            fci?.let { out.addAll(it) }
            gpoTlvs?.let { out.addAll(it) }
            for (r in records) out.addAll(r.tlvs)
            return out
        }

        fun find(tag: String): Tlv? = allTlvs().firstNotNullOfOrNull { it.find(tag) }
        fun value(tag: String): ByteArray? = find(tag)?.value
        fun fciValue(tag: String): ByteArray? = fci?.firstNotNullOfOrNull { it.find(tag) }?.value

        fun withRecords(records: List<AppRecord>) = Application(
            aid, label, scheme, source, priority, fci, aip, afl, records, dataObjects, gpoTlvs,
        )

        fun withDataObjects(data: Map<String, ByteArray>) = Application(
            aid, label, scheme, source, priority, fci, aip, afl, records, data, gpoTlvs,
        )
    }

    class AflEntry(val sfi: Int, val first: Int, val last: Int, val offlineAuth: Int)

    // ---------------------------------------------------------------------- SELECT / PSE / PPSE

    fun selectName(send: Transceiver, name: ByteArray): Pair<Response, List<Tlv>> {
        val resp = send.send(ApduCommands.select(name))
        val parsed = if (resp.data.isNotEmpty()) TlvCodec.parse(resp.data) else emptyList()
        return resp to parsed
    }

    private fun appFromTemplate(tmpl: Tlv, source: String): Application? {
        val aid = tmpl.find("4F") ?: return null
        val label = tmpl.find("50")
        val prio = tmpl.find("87")
        return Application(
            aid = Hex.of(aid.value),
            label = label?.let { Hex.text(it.value) } ?: "",
            scheme = Aids.ridScheme(Hex.of(aid.value)),
            source = source,
            priority = prio?.value?.firstOrNull()?.let { it.toInt() and 0xFF },
        )
    }

    /** Application templates inside a PPSE/PSE FCI (0x61 -> 4F / 50 / 87). */
    fun appsFromFci(fci: List<Tlv>, source: String): List<Application> {
        val apps = ArrayList<Application>()
        for (root in fci) for (tmpl in root.findAll("61")) {
            appFromTemplate(tmpl, source)?.let { apps.add(it) }
        }
        return apps
    }

    /** Selects PSE/PPSE and extracts the application list (PPSE FCI or contact PSE directory). */
    fun readPseDirectory(send: Transceiver, name: ByteArray, source: String): List<Application> {
        val (resp, fci) = selectName(send, name)
        if (!resp.ok) return emptyList()
        val apps = ArrayList<Application>()
        apps.addAll(appsFromFci(fci, source))
        if (apps.isEmpty() && source == "PSE") {
            val sfiT = fci.firstNotNullOfOrNull { it.find("88") }
            val sfi = sfiT?.value?.firstOrNull()?.toInt()?.and(0xFF) ?: 1
            for (rec in 1..16) {
                val r = send.send(ApduCommands.readRecord(rec, sfi))
                if (!r.ok) break
                for (root in TlvCodec.parse(r.data)) for (tmpl in root.findAll("61")) {
                    appFromTemplate(tmpl, source)?.let { apps.add(it) }
                }
            }
        }
        return apps
    }

    fun bruteforceAids(send: Transceiver, aidList: List<String> = Aids.KNOWN_AIDS.keys.filter { it !in Aids.NOT_BRUTEFORCED }): List<Application> {
        val apps = ArrayList<Application>()
        for (aidHex in aidList) {
            val resp: Response
            val fci: List<Tlv>
            try {
                val r = selectName(send, Hex.bytes(aidHex))
                resp = r.first
                fci = r.second
            } catch (_: Exception) {
                continue
            }
            if (resp.ok || resp.sw1 == 0x62 || resp.sw1 == 0x63) {
                val label = fci.firstNotNullOfOrNull { it.find("50") }
                val df = fci.firstNotNullOfOrNull { it.find("84") }
                val realAid = df?.let { Hex.of(it.value) } ?: aidHex.uppercase()
                apps.add(Application(
                    aid = realAid,
                    label = label?.let { Hex.text(it.value) } ?: "",
                    scheme = Aids.ridScheme(realAid),
                    source = "bruteforce",
                    fci = fci,
                ))
            }
        }
        return apps
    }

    /** PPSE -> PSE -> (optional) AID brute force. */
    fun discover(send: Transceiver, brute: Boolean = true): List<Application> {
        val apps = ArrayList<Application>()
        apps.addAll(readPseDirectory(send, Aids.PPSE_BYTES, "PPSE"))
        apps.addAll(readPseDirectory(send, Aids.PSE_BYTES, "PSE"))
        val seen = apps.map { it.aid }.toMutableSet()
        if (brute) {
            for (a in bruteforceAids(send)) {
                if (seen.add(a.aid)) apps.add(a)
            }
        }
        return apps
    }

    // ------------------------------------------------------------------- SELECT app + GPO + records

    fun selectApplication(send: Transceiver, aidHex: String, source: String = "select"): Application {
        val aid = aidHex.uppercase().replace(" ", "")
        val (resp, fci) = selectName(send, Hex.bytes(aid))
        val label = fci.firstNotNullOfOrNull { it.find("50") }
        val ok = resp.ok
        return Application(
            aid = aid,
            label = label?.let { Hex.text(it.value) } ?: "",
            scheme = Aids.ridScheme(aid),
            source = if (ok) source else "$source:${resp.swHex}",
            fci = fci,
        )
    }

    fun buildPdol(app: Application, profile: Map<String, ByteArray>): ByteArray {
        val pdolT = app.fci?.firstNotNullOfOrNull { it.find("9F38") } ?: return ByteArray(0)
        if (pdolT.value.isEmpty()) return ByteArray(0)
        return TlvCodec.buildDol(TlvCodec.parseDol(pdolT.value), profile)
    }

    fun getProcessingOptions(send: Transceiver, app: Application, profile: Map<String, ByteArray> = defaultProfile()): Pair<Response, Application> {
        val pdol = buildPdol(app, profile)
        val resp = send.send(ApduCommands.getProcessingOptions(pdol))
        val updated = if (resp.ok) parseGpo(resp.data, app) else app
        return resp to updated
    }

    fun parseGpo(data: ByteArray, app: Application): Application {
        val parsed = TlvCodec.parse(data)
        val fmt1 = parsed.firstNotNullOfOrNull { it.find("80") }
        if (fmt1 != null && fmt1.value.isNotEmpty()) {
            val aip = fmt1.value.copyOfRange(0, minOf(2, fmt1.value.size))
            val afl = if (fmt1.value.size > 2) fmt1.value.copyOfRange(2, fmt1.value.size) else ByteArray(0)
            return Application(app.aid, app.label, app.scheme, app.source, app.priority, app.fci, aip, afl, app.records, app.dataObjects, app.gpoTlvs)
        }
        val tmpl = parsed.firstNotNullOfOrNull { it.find("77") }
        val inner = if (tmpl != null && tmpl.children.isNotEmpty()) tmpl.children else parsed
        val aip = inner.firstNotNullOfOrNull { it.find("82") }?.value
        val afl = inner.firstNotNullOfOrNull { it.find("94") }?.value
        return Application(app.aid, app.label, app.scheme, app.source, app.priority, app.fci, aip, afl, app.records, app.dataObjects, inner)
    }

    fun parseAfl(afl: ByteArray): List<AflEntry> {
        val out = ArrayList<AflEntry>()
        var i = 0
        while (i + 3 < afl.size) {
            val b1 = afl[i].toInt() and 0xFF
            out.add(AflEntry(
                sfi = b1 ushr 3,
                first = afl[i + 1].toInt() and 0xFF,
                last = afl[i + 2].toInt() and 0xFF,
                offlineAuth = afl[i + 3].toInt() and 0xFF,
            ))
            i += 4
        }
        return out
    }

    fun readAflRecords(send: Transceiver, app: Application): Application {
        val afl = app.afl ?: return app
        val records = ArrayList<AppRecord>()
        for (e in parseAfl(afl)) {
            if (e.sfi == 0) continue
            for (rec in e.first..e.last) {
                val r = send.send(ApduCommands.readRecord(rec, e.sfi))
                if (r.ok && r.data.isNotEmpty()) records.add(AppRecord(e.sfi, rec, r.data))
            }
        }
        return app.withRecords(records)
    }

    /** Raw sweep of SFI/record pairs outside the official AFL (useful for hidden data). */
    fun sweepRecords(send: Transceiver, maxSfi: Int = 31, maxRec: Int = 16): List<AppRecord> {
        val found = ArrayList<AppRecord>()
        for (sfi in 1..maxSfi) {
            var emptyStreak = 0
            for (rec in 1..maxRec) {
                val r = send.send(ApduCommands.readRecord(rec, sfi))
                if (r.ok && r.data.isNotEmpty()) {
                    found.add(AppRecord(sfi, rec, r.data))
                    emptyStreak = 0
                } else {
                    emptyStreak++
                    if (emptyStreak >= 3 && rec >= 3) break
                }
            }
        }
        return found
    }

    /** Keeps one record per (SFI, record) pair — the log reader and the sweep can overlap. */
    fun dedupeRecords(app: Application): Application {
        val seen = HashSet<String>()
        val out = app.records.filter { seen.add("%02X-%02X".format(it.sfi, it.record)) }
        return if (out.size == app.records.size) app else app.withRecords(out)
    }

    fun mergeRecords(app: Application, extra: List<AppRecord>): Application {
        val have = app.records.map { it.sfi to it.record }.toSet()
        val fresh = extra.filter { (it.sfi to it.record) !in have }
        return app.withRecords(app.records + fresh)
    }

    // -------------------------------------------------------------------------------------- GET DATA

    val COMMON_GET_DATA_TAGS: List<Int> = listOf(
        0x9F36, // ATC
        0x9F13, // Last online ATC
        0x9F17, // PIN try counter
        0x9F4F, // Log format
        0x9F4D, // Log entry
        0x9F50, // Offline accumulator balance
        0x9F51, // App currency code
        0x9F52, // Application default action
        0x9F5C, // Cumulative total
        0x9F6E, // Form factor / third party
        0x9F7F, // CPLC (chip life cycle)
        0x0101, 0x0102, // proprietary (some CTFs hide data here)
        0xBF0C,
    )

    fun getDataSweep(send: Transceiver, tags: List<Int> = COMMON_GET_DATA_TAGS): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        for (tag in tags) {
            val r = send.send(ApduCommands.getData(tag))
            if (r.ok && r.data.isNotEmpty()) {
                val key = "%04X".format(tag)
                out[key] = tlvValueOf(r.data, key)
            }
        }
        return out
    }

    /** GET DATA answers normally carry the data object with its TLV header; strip it when it matches. */
    private fun tlvValueOf(data: ByteArray, expectedTag: String): ByteArray {
        val parsed = TlvCodec.parse(data)
        val hit = parsed.firstOrNull { it.tag == expectedTag }
        return hit?.value ?: data
    }

    // ------------------------------------------------------------------------------ cardholder data

    fun extractCardholder(tlvs: List<Tlv>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        fun find(tag: String): Tlv? = tlvs.firstNotNullOfOrNull { it.find(tag) }
        find("5A")?.let { out["pan"] = Hex.of(it.value).trimEnd('F') }
        find("57")?.let { t ->
            out["track2"] = Hex.of(t.value)
            val t2 = Track.parseTrack2Emv(t.value)
            if (t2 != null) {
                if (!out.containsKey("pan")) out["pan"] = t2.pan
                if (t2.expiry.isNotEmpty()) out["expiry_track2"] = t2.expiry
                if (t2.serviceCode.isNotEmpty()) out["service_code"] = t2.serviceCode
            }
        }
        find("5F24")?.let { out["expiry"] = Hex.of(it.value) }
        find("5F20")?.let { out["cardholder"] = Hex.text(it.value) }
        find("5F34")?.let { out["pan_seq"] = Hex.of(it.value) }
        return out
    }

    // -------------------------------------------------------------------------------- transaction log

    class LogEntry(val record: Int, val fields: List<Tlv>)

    /**
     * Reads the card's transaction log when the card advertises it (9F4F format + 9F4D file/count,
     * usually in the FCI). Log records are appended to the application's records and decoded per
     * the 9F4F DOL format.
     */
    fun readLog(send: Transceiver, app: Application): Pair<Application, List<LogEntry>> {
        val format = app.dataObjects["9F4F"]
            ?: app.fciValue("9F4F")
            ?: app.gpoTlvs?.firstNotNullOfOrNull { it.find("9F4F") }?.value
            ?: return app to emptyList()
        val entry = app.fciValue("9F4D")
            ?: app.gpoTlvs?.firstNotNullOfOrNull { it.find("9F4D") }?.value
            ?: return app to emptyList()
        if (entry.size < 2) return app to emptyList()
        val sfi = (entry[0].toInt() and 0xFF) and 0x1F
        val count = entry[1].toInt() and 0xFF
        if (sfi == 0 || count == 0) return app to emptyList()
        val dol = TlvCodec.parseDol(format)
        if (dol.isEmpty()) return app to emptyList()
        val entries = ArrayList<LogEntry>()
        val records = ArrayList<AppRecord>()
        for (rec in 1..minOf(count, 64)) {
            val r = send.send(ApduCommands.readRecord(rec, sfi))
            if (!r.ok || r.data.isEmpty()) continue
            records.add(AppRecord(sfi, rec, r.data))
            val fields = ArrayList<Tlv>()
            var at = 0
            for ((tag, len) in dol) {
                if (at + len > r.data.size) break
                fields.add(Tlv(tag, r.data.copyOfRange(at, at + len)))
                at += len
            }
            if (fields.isNotEmpty()) entries.add(LogEntry(rec, fields))
        }
        return app.withRecords(app.records + records) to entries
    }

    /** Full per-application exploration: SELECT, GPO, AFL records, optional sweep, GET DATA, log. */
    fun exploreApplication(
        send: Transceiver, aid: String, profile: Map<String, ByteArray>, source: String = "select",
        getData: Boolean = true, wantLog: Boolean = true, sweep: Boolean = false,
    ): AppExplore {
        val selected = selectApplication(send, aid, source)
        val (gpoResp, afterGpo) = getProcessingOptions(send, selected, profile)
        var app = readAflRecords(send, afterGpo)
        if (sweep) app = mergeRecords(app, sweepRecords(send))
        if (getData) {
            val data = getDataSweep(send)
            app = app.withDataObjects(data)
        }
        val log: List<LogEntry>
        if (wantLog) {
            val pair = readLog(send, app)
            app = pair.first
            log = pair.second
        } else {
            log = emptyList()
        }
        return AppExplore(app, gpoResp, log)
    }

    class AppExplore(val app: Application, val gpoResponse: Response, val log: List<LogEntry>)

    class LogRow(val record: Int, val fields: List<Tlv>)

    /** Decodes the log rows of a stored capture (FCI TLVs + GET DATA + records) using 9F4F/9F4D. */
    fun decodeLog(fci: List<Tlv>, getData: Map<String, String>, records: List<AppRecord>): List<LogRow> {
        val formatHex = getData["9F4F"] ?: return emptyList()
        val format = Hex.bytesOrNull(formatHex) ?: return emptyList()
        val dol = TlvCodec.parseDol(format)
        if (dol.isEmpty()) return emptyList()
        val entry = fci.firstNotNullOfOrNull { it.find("9F4D") }?.value ?: return emptyList()
        if (entry.size < 2) return emptyList()
        val sfi = (entry[0].toInt() and 0xFF) and 0x1F
        if (sfi == 0) return emptyList()
        val rows = ArrayList<LogRow>()
        for (r in records.filter { it.sfi == sfi }.sortedBy { it.record }) {
            val fields = ArrayList<Tlv>()
            var at = 0
            for ((tag, len) in dol) {
                if (at + len > r.raw.size) break
                fields.add(Tlv(tag, r.raw.copyOfRange(at, at + len)))
                at += len
            }
            if (fields.isNotEmpty()) rows.add(LogRow(r.record, fields))
        }
        return rows
    }
}
