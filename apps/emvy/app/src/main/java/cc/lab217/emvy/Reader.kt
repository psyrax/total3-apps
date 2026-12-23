package cc.lab217.emvy

/** Raw console destination: a card reader or a SAM/PSAM socket (slots 1..4). */
enum class Target(val label: String, val samSlot: Int?) {
    CHIP("CHIP", null), NFC("NFC", null), SAM1("SAM 1", 1), SAM2("SAM 2", 2), SAM3("SAM 3", 3), SAM4("SAM 4", 4);

    val isSam: Boolean get() = samSlot != null
    val isCard: Boolean get() = samSlot == null
}

/**
 * Card operations over Lab Master's agent: the automatic scan (chip -> contactless + stripe in
 * one window), the full EMV exploration, the raw APDU console, chip + NIP (offline plaintext
 * VERIFY) and the SAM/PSAM probe.
 */
object Reader {
    /** A user-level failure with a sentence to show. */
    class Failure(message: String) : Exception(message)

    class ReadResult(
        val kind: String,                 // "chip" | "nfc" | "banda"
        val atr: String = "",
        val uid: String = "",
        val atqa: String = "",
        val atqb: String = "",
        val sak: Int? = null,
        val ats: String = "",
        val dump: CardDump,
        val transcript: List<Exchange> = emptyList(),
        val tracks: List<String> = emptyList(),
    )

    private fun agentExchange(sid: String, cmd: ByteArray): Response? {
        val line = try {
            Agent.apdu(sid, Hex.of(cmd))
        } catch (e: Agent.Down) {
            throw Failure("Se cortó la conexión con el agente: ${e.message}")
        }
        if (line.silent) return null
        if (line.error != null) {
            if (line.error.startsWith("refused:")) throw Failure("El bloqueo de tarjetas rechazó la APDU: ${line.error.removePrefix("refused:")}")
            return null
        }
        val rsp = line.rsp
        if (rsp == null || rsp.size < 2) return null
        return Response(rsp.copyOfRange(0, rsp.size - 2), rsp[rsp.size - 2].toInt() and 0xFF, rsp[rsp.size - 1].toInt() and 0xFF)
    }

    // -------------------------------------------------------------------------------------- scan

    /**
     * Automatic scan: contact chip first (instant); if the slot is empty, waits up to 25 s for a
     * contactless card or a swipe, both at once, in the agent (`cardopen auto`).
     */
    fun scan(settings: Settings = Settings(), onStage: (String) -> Unit): ReadResult {
        onStage("SONDEANDO CHIP…")
        val icc = try {
            Agent.open("icc")
        } catch (e: Agent.Down) {
            throw Failure(downMessage(e))
        }
        if (icc.optBoolean("ok")) {
            val sid = icc.getString("sid")
            try {
                return readOn(sid, "chip", atr = icc.optString("atr"), settings = settings, onStage = onStage)
            } finally {
                Agent.close(sid)
            }
        }
        if (icc.optString("error").startsWith("ICC_OPEN")) {
            throw Failure("Hay una tarjeta en el chip pero no contesta: ${icc.optString("error")}")
        }
        onStage("ACERCA O DESLIZA LA TARJETA…")
        val any = try {
            Agent.open("auto", waitMs = 25_000)
        } catch (e: Agent.Down) {
            throw Failure(downMessage(e))
        }
        if (!any.optBoolean("ok")) {
            val err = any.optString("error")
            if (err == "no_card") throw Failure("No se detectó ninguna tarjeta: ni en el chip, ni sin contacto, ni por la banda.")
            throw Failure("Sin lectura: $err")
        }
        if (any.optString("reader") == "msr") {
            val tracks = ArrayList<String>()
            any.optJSONArray("tracks")?.let { arr -> for (i in 0 until arr.length()) tracks.add(arr.optString(i)) }
            return swipeResult(tracks)
        }
        val sid = any.getString("sid")
        try {
            return readOn(
                sid, "nfc",
                uid = any.optString("uid"), atqa = any.optString("atqa"), atqb = any.optString("atqb"),
                sak = any.optInt("sak", -1).takeIf { it >= 0 }, ats = any.optString("ats"),
                settings = settings, onStage = onStage,
            )
        } finally {
            Agent.close(sid)
        }
    }

    private fun downMessage(e: Agent.Down): String =
        "No hay puente con el lector: Lab Master (agente POSIL en 127.0.0.1:9091) no responde. " +
            "Abre Lab Master y activa el mosaico AGENTE. (${e.message})"

    fun swipeResult(tracks: List<String>): ReadResult {
        val blobs = ArrayList<Search.Blob>()
        for (i in 0 until minOf(3, tracks.size)) {
            if (tracks[i].isNotEmpty()) blobs.add(Search.Blob("TRACK${i + 1}", Hex.of(tracks[i].toByteArray(Charsets.US_ASCII))))
        }
        val dump = CardDump(atr = "", atrInfo = mapOf("via" to "banda"), reader = CardDump.READER, applications = emptyList(), blobs = blobs)
        return ReadResult(kind = "banda", dump = dump, tracks = tracks)
    }

    private fun readOn(
        sid: String, kind: String, atr: String = "", uid: String = "", atqa: String = "",
        atqb: String = "", sak: Int? = null, ats: String = "", settings: Settings = Settings(),
        onStage: (String) -> Unit,
    ): ReadResult {
        val transcript = ArrayList<Exchange>()
        val send = Transceiver(RawTransport { cmd -> agentExchange(sid, cmd) }, transcript)
        val profile = settings.profileMap()
        val blobs = ArrayList<Search.Blob>()
        if (atr.isNotEmpty()) blobs.add(Search.Blob("ATR", atr))
        if (ats.isNotEmpty()) blobs.add(Search.Blob("ATS", ats))
        if (atqa.isNotEmpty()) blobs.add(Search.Blob("ATQA", atqa))
        if (atqb.isNotEmpty()) blobs.add(Search.Blob("ATQB", atqb))
        if (uid.isNotEmpty()) blobs.add(Search.Blob("UID", uid))

        onStage("LEYENDO PPSE / PSE…")
        val outApps = ArrayList<AppDump>()
        val seen = HashSet<String>()

        fun exploreCandidate(cand: Emv.Application) {
            onStage("LEYENDO ${cand.aid}")
            val ex = try {
                Emv.exploreApplication(
                    send, cand.aid, profile, source = cand.source,
                    getData = settings.getDataSweep, wantLog = settings.readLog, sweep = settings.sweepRecords,
                )
            } catch (e: Failure) {
                throw e
            } catch (_: Exception) {
                return
            }
            val app = ex.app
            val label = app.label.ifEmpty { cand.label }
            val tlvs = app.allTlvs()
            val cardholder = Emv.extractCardholder(tlvs)
            val recs = app.records
            val getData = LinkedHashMap<String, String>()
            for ((k, v) in app.dataObjects) getData[k] = Hex.of(v)
            outApps.add(AppDump(
                aid = app.aid, label = label, scheme = app.scheme, source = cand.source,
                aip = app.aip?.let { Hex.of(it) }, afl = app.afl?.let { Hex.of(it) },
                cardholder = cardholder, records = recs, getData = getData,
            ))
            app.fci?.takeIf { it.isNotEmpty() }?.let { blobs.add(Search.Blob("${app.aid}:FCI", Hex.of(TlvCodec.encode(it)))) }
            if (ex.gpoResponse.data.isNotEmpty()) blobs.add(Search.Blob("${app.aid}:GPO", Hex.of(ex.gpoResponse.data)))
            for (r in recs) {
                blobs.add(Search.Blob("${app.aid}:SFI%02X:R%02d".format(r.sfi, r.record), Hex.of(r.raw)))
            }
            for ((k, v) in app.dataObjects) blobs.add(Search.Blob("${app.aid}:GETDATA:$k", Hex.of(v)))
        }

        // 1) PPSE (kept as a blob) and PSE directory: the apps the card itself advertises.
        runCatching {
            val (resp, fci) = Emv.selectName(send, Aids.PPSE_BYTES)
            if (resp.ok && resp.data.isNotEmpty()) {
                blobs.add(Search.Blob("PPSE", Hex.of(resp.data)))
                for (a in Emv.appsFromFci(fci, "PPSE")) if (seen.add(a.aid)) exploreCandidate(a)
            }
        }
        val pseApps = try {
            Emv.readPseDirectory(send, Aids.PSE_BYTES, "PSE")
        } catch (_: Exception) {
            emptyList()
        }
        for (a in pseApps) if (seen.add(a.aid)) exploreCandidate(a)

        // 2) Public AID dictionary for whatever the directories did not list (plus the user's own
        // AIDs). GlobalPlatform manager/ISD are excluded: selecting an ISD locks JCOP cards.
        if (settings.bruteForce) {
            onStage("BARRIDO DE AIDs…")
            val bruteList = settings.bruteList(seen)
            for (a in Emv.bruteforceAids(send, bruteList)) {
                if (seen.add(a.aid)) exploreCandidate(a)
            }
        }

        // 3) Non-EMV NFC: Calypso (CDMX mobility) and NFC Forum Type 4 NDEF.
        if (settings.readCalypso) {
            onStage("CALYPSO…")
            runCatching { blobs.addAll(Calypso.probe(send)) }
        }
        if (settings.readNdef && kind != "banda") {
            onStage("NDEF…")
            runCatching { Ndef.probe(send)?.let { blobs.addAll(it) } }
        }

        val dump = CardDump(
            atr = atr.ifEmpty { ats },
            atrInfo = linkedMapOf<String, String>().apply {
                put("via", kind)
                if (uid.isNotEmpty()) put("uid", uid)
                if (atqa.isNotEmpty()) put("atqa", atqa)
                if (atqb.isNotEmpty()) put("atqb", atqb)
                if (sak != null) put("sak", "%02X".format(sak))
                if (ats.isNotEmpty()) put("ats", ats)
            },
            reader = CardDump.READER,
            applications = outApps,
            blobs = blobs,
        )
        return ReadResult(kind, atr, uid, atqa, atqb, sak, ats, dump, transcript)
    }

    // --------------------------------------------------------------------------------- raw console

    class RawResult(
        val exchanges: List<Exchange>,
        val atr: String?,
        val uid: String?,
        val problem: String?,
    )

    /**
     * Runs [commands] (hex strings) on [target] through the agent. Each APDU is its own request so
     * a slow or silent card does not hold the whole batch; a refused or failed line is recorded
     * with the problem text. Card targets are gated here and in the agent; SAM targets are raw.
     */
    fun raw(target: Target, commands: List<String>, waitMs: Long = 8_000, allowPin: Boolean = false, onStage: (String) -> Unit = {}): RawResult {
        val hexes = commands.map { it.filter { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' }.uppercase() }.filter { it.length >= 8 && it.length % 2 == 0 }
        if (hexes.isEmpty()) return RawResult(emptyList(), null, null, "Ninguna APDU válida (mínimo 4 bytes, hex par).")
        if (target.isCard) {
            for (h in hexes) {
                val refusal = Refusal.refusal(Hex.bytes(h), allowPinVerify = allowPin)
                if (refusal != null) return RawResult(emptyList(), null, null, "Bloqueado por la política de tarjetas: $refusal (APDU $h)")
            }
        }
        val opened = try {
            when {
                target.isSam -> Agent.open("sam", slot = target.samSlot ?: 1)
                target == Target.CHIP -> Agent.open("icc", allowPin = allowPin)
                else -> {
                    onStage("ACERCA LA TARJETA…")
                    Agent.open("picc", waitMs = waitMs, allowPin = allowPin)
                }
            }
        } catch (e: Agent.Down) {
            return RawResult(emptyList(), null, null, downMessage(e))
        }
        if (!opened.optBoolean("ok")) {
            val err = opened.optString("error")
            val text = when {
                target.isSam -> "El socket ${target.label} no abre: $err"
                target == Target.CHIP && err.startsWith("ICC_OPEN") -> "Hay tarjeta pero no abre: $err"
                target == Target.CHIP -> "No hay tarjeta en la ranura del chip."
                err == "no_card" -> "No se detectó ninguna tarjeta sin contacto."
                else -> "Sin lectura en ${target.label}: $err"
            }
            return RawResult(emptyList(), null, null, text)
        }
        val sid = opened.getString("sid")
        val atr = opened.optString("atr").ifEmpty { null }
        val uid = opened.optString("uid").ifEmpty { null }
        val exchanges = ArrayList<Exchange>()
        try {
            for (h in hexes) {
                val line = try {
                    Agent.apdu(sid, h)
                } catch (e: Agent.Down) {
                    return RawResult(exchanges, atr, uid, "Se cortó la conexión: ${e.message}")
                }
                val rsp = line.rsp
                if (rsp != null) {
                    exchanges.add(Exchange(Hex.bytes(h), rsp, 0))
                } else {
                    val why = line.error ?: if (line.silent) "sin respuesta (tarjeta muda)" else "error"
                    exchanges.add(Exchange(Hex.bytes(h), ByteArray(0), 0))
                    return RawResult(exchanges, atr, uid, "$h → $why")
                }
            }
        } finally {
            Agent.close(sid)
        }
        return RawResult(exchanges, atr, uid, null)
    }

    // ---------------------------------------------------------------------------------- chip + NIP

    class PinResult(val ok: Boolean, val message: String, val aid: String?, val sw: String?)

    /** AIDs tried when the card's application is not known (same public list as the desk tools). */
    private val PIN_AIDS = listOf(
        "A0000000031010", "A0000000032010", "A0000000041010", "A0000000043060",
        "A00000002501", "A0000007241010", "A0000001523010", "A0000000651010", "A000000333010101",
    )

    /**
     * Sends an offline plaintext PIN VERIFY (00 20 00 80 08 <block>) to the contact chip after
     * selecting the payment application. The PIN travels only to the chip; it is never logged or
     * kept, and both the block and the caller's array are zeroed.
     */
    fun verifyPin(aid: String?, pin: CharArray): PinResult {
        if (pin.size !in 4..12 || pin.any { it !in '0'..'9' }) return PinResult(false, "El NIP debe tener 4 dígitos.", null, null)
        val block = Refusal.pinBlockFormat2(pin)
        val verify = ApduCommands.verifyPlain(block).toBytes()
        block.fill(0)
        try {
            val opened = try {
                Agent.open("icc", allowPin = true)
            } catch (e: Agent.Down) {
                return PinResult(false, downMessage(e), null, null)
            }
            if (!opened.optBoolean("ok")) {
                val err = opened.optString("error")
                val msg = if (err == "no_card") "No hay tarjeta en la ranura del chip." else "La tarjeta no abre: $err"
                return PinResult(false, msg, null, null)
            }
            val sid = opened.getString("sid")
            try {
                val candidates = if (!aid.isNullOrEmpty()) listOf(aid) else PIN_AIDS
                var chosen: String? = null
                for (c in candidates) {
                    val sel = Agent.apdu(sid, Hex.of(ApduCommands.selectHex(c).toBytes()))
                    val rsp = sel.rsp
                    if (rsp != null && rsp.size >= 2) {
                        val sw = ((rsp[rsp.size - 2].toInt() and 0xFF) shl 8) or (rsp[rsp.size - 1].toInt() and 0xFF)
                        if (sw == 0x9000) {
                            chosen = c
                            break
                        }
                    }
                }
                if (chosen == null) return PinResult(false, "La tarjeta no aceptó ninguna aplicación de pago conocida.", null, null)
                val line = Agent.apdu(sid, Hex.of(verify))
                val rsp = line.rsp
                if (rsp == null) {
                    return PinResult(false, "La tarjeta no respondió al VERIFY: ${line.error ?: "muda"}", chosen, null)
                }
                val sw = ((rsp[rsp.size - 2].toInt() and 0xFF) shl 8) or (rsp[rsp.size - 1].toInt() and 0xFF)
                val swHex = "%04X".format(sw)
                return when {
                    sw == 0x9000 -> PinResult(true, "NIP correcto (VERIFY 9000).", chosen, swHex)
                    (sw shr 8) == 0x63 && (sw and 0xF0) == 0xC0 -> {
                        val left = sw and 0x0F
                        if (left == 0) PinResult(false, "NIP incorrecto: tarjeta bloqueada ($swHex).", chosen, swHex)
                        else PinResult(false, "NIP incorrecto: quedan $left intentos ($swHex).", chosen, swHex)
                    }
                    else -> PinResult(false, "La tarjeta respondió $swHex (${ApduCommands.statusWord(sw shr 8, sw and 0xFF)}).", chosen, swHex)
                }
            } finally {
                Agent.close(sid)
            }
        } finally {
            verify.fill(0)
            pin.fill('\u0000')
        }
    }

    // ------------------------------------------------------------------------------ NIP auth

    class AuthOutcome(
        val result: ReadResult,
        val verified: Boolean,
        val lines: List<String>,
        val burnedTry: Boolean,
    )

    private fun mergeRecs(old: List<Emv.AppRecord>, fresh: List<Emv.AppRecord>): List<Emv.AppRecord> {
        val out = LinkedHashMap<String, Emv.AppRecord>()
        for (r in old) out["${r.sfi}-${r.record}"] = r
        for (r in fresh) out["${r.sfi}-${r.record}"] = r
        return out.values.sortedWith(compareBy({ it.sfi }, { it.record }))
    }

    /**
     * "Authorize with NIP": re-opens the card (chip first, else the 25 s contactless window) with
     * the gate's PIN exception enabled, sends ONE offline plaintext VERIFY per application the
     * card advertised and, on 9000, re-reads the application in depth: GPO, AFL + full record
     * sweep, GET DATA (common + extended tags), transaction log and GET CHALLENGE. The previous
     * capture is merged (records and data objects are unioned, the re-read wins on clashes).
     * Wrong/blocked PIN stops at once; the block and the caller's array are zeroed.
     */
    fun authorizeWithPin(prev: CardDump, pin: CharArray, settings: Settings = Settings(), onStage: (String) -> Unit = {}): AuthOutcome {
        if (pin.size !in 4..12 || pin.any { it !in '0'..'9' }) throw Failure("El NIP debe tener 4 dígitos.")
        val block = Refusal.pinBlockFormat2(pin)
        try {
            onStage("SONDEANDO CHIP…")
            var opened = try {
                Agent.open("icc", allowPin = true)
            } catch (e: Agent.Down) {
                throw Failure(downMessage(e))
            }
            var kind = "chip"
            if (!opened.optBoolean("ok")) {
                onStage("ACERCA LA TARJETA…")
                opened = try {
                    Agent.open("picc", waitMs = 25_000, allowPin = true)
                } catch (e: Agent.Down) {
                    throw Failure(downMessage(e))
                }
                kind = "nfc"
            }
            if (!opened.optBoolean("ok")) {
                val err = opened.optString("error")
                if (err == "no_card") throw Failure("No se detectó ninguna tarjeta: ni en el chip ni sin contacto.")
                throw Failure("Sin lectura: $err")
            }
            val sid = opened.getString("sid")
            try {
                val transcript = ArrayList<Exchange>()
                val send = Transceiver(RawTransport { cmd -> agentExchange(sid, cmd) }, transcript)
                onStage("VERIFICANDO NIP…")
                val aids = prev.applications.map { it.aid }.ifEmpty {
                    Emv.discover(send, brute = settings.bruteForce).map { it.aid }
                }
                val auth = Auth.authorize(
                    send, aids, block, settings.profileMap(),
                    getData = settings.getDataSweep, wantLog = settings.readLog, sweep = true,
                )
                val verified = auth.any { it.verified }
                val lines = ArrayList<String>()
                val outApps = ArrayList<AppDump>()
                val newBlobs = ArrayList<Search.Blob>()
                val replaced = HashSet<String>()
                for (a in auth) {
                    lines.add("${a.aid}: ${a.note}")
                    val app = a.app ?: continue
                    val old = prev.applications.firstOrNull { it.aid == a.aid }
                    val recs = mergeRecs(old?.records ?: emptyList(), app.records)
                    val gd = LinkedHashMap<String, String>()
                    old?.getData?.forEach { (k, v) -> gd[k] = v }
                    for ((k, v) in app.dataObjects) gd[k] = Hex.of(v)
                    val cardholder = Emv.extractCardholder(app.allTlvs())
                    outApps.add(AppDump(
                        aid = app.aid,
                        label = app.label.ifEmpty { selectedLabelOf(prev, a.aid) },
                        scheme = app.scheme,
                        source = old?.source ?: app.source,
                        aip = app.aip?.let { Hex.of(it) } ?: old?.aip,
                        afl = app.afl?.let { Hex.of(it) } ?: old?.afl,
                        cardholder = if (cardholder.isNotEmpty()) cardholder else (old?.cardholder ?: emptyMap()),
                        records = recs,
                        getData = gd,
                    ))
                    replaced.add(app.aid)
                    app.fci?.takeIf { it.isNotEmpty() }?.let { newBlobs.add(Search.Blob("${app.aid}:FCI", Hex.of(TlvCodec.encode(it)))) }
                    a.gpoResponse?.takeIf { it.data.isNotEmpty() }?.let { newBlobs.add(Search.Blob("${app.aid}:GPO", Hex.of(it.data))) }
                    for (r in recs) newBlobs.add(Search.Blob("${app.aid}:SFI%02X:R%02d".format(r.sfi, r.record), Hex.of(r.raw)))
                    for ((k, v) in app.dataObjects) newBlobs.add(Search.Blob("${app.aid}:GETDATA:$k", Hex.of(v)))
                    a.challenge?.let { newBlobs.add(Search.Blob("${app.aid}:CHALLENGE", Hex.of(it))) }
                }
                for (o in prev.applications) if (o.aid !in replaced) outApps.add(o)
                val kept = prev.blobs.filterNot { b -> replaced.any { b.source.startsWith("$it:") } }
                val merged = CardDump(prev.atr, prev.atrInfo, prev.reader, outApps, kept + newBlobs)
                val result = ReadResult(
                    kind = kind, atr = prev.atr, uid = prev.atrInfo["uid"] ?: "",
                    atqa = prev.atrInfo["atqa"] ?: "", atqb = prev.atrInfo["atqb"] ?: "",
                    sak = prev.atrInfo["sak"]?.toIntOrNull(16), ats = prev.atrInfo["ats"] ?: "",
                    dump = merged, transcript = transcript,
                )
                val burned = auth.any { (it.verifySw shr 8) == 0x63 || it.verifySw == 0x6983 }
                return AuthOutcome(result, verified, lines, burned)
            } finally {
                Agent.close(sid)
            }
        } finally {
            block.fill(0)
            pin.fill('\u0000')
        }
    }

    private fun selectedLabelOf(prev: CardDump, aid: String): String =
        prev.applications.firstOrNull { it.aid == aid }?.label ?: ""

    // ---------------------------------------------------------------------------------- SAM / PSAM

    class SamSlot(val slot: Int, val available: Boolean, val present: Boolean, val open: Boolean, val atr: String, val note: String)

    fun samProbe(paramsHex: String = ""): List<SamSlot> {
        val o = Agent.sams(paramsHex)
        if (!o.optBoolean("ok")) throw Failure(o.optString("error").ifEmpty { "el agente no respondió" })
        val out = ArrayList<SamSlot>()
        val arr = o.optJSONArray("slots") ?: return out
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            out.add(SamSlot(
                slot = s.optInt("slot"), available = s.optBoolean("available"),
                present = s.optBoolean("present"), open = s.optBoolean("open"),
                atr = s.optString("atr"), note = s.optString("note"),
            ))
        }
        return out
    }

    // ----------------------------------------------------------------------------- SIM via chip

    /**
     * Reads a SIM/USIM inserted in the contact card slot — the same reader (and same session
     * bridge) that Chip + NIP uses. Returns the decoded files list in the SIM screen model.
     */
    fun readChipSim(onStage: (String) -> Unit = {}): SimChip.Result {
        val opened = try {
            Agent.open("icc")
        } catch (e: Agent.Down) {
            throw Failure(downMessage(e))
        }
        if (!opened.optBoolean("ok")) {
            val err = opened.optString("error")
            throw Failure(if (err == "no_card") "No hay tarjeta/SIM en la ranura del chip." else "La ranura del chip no abre: $err")
        }
        val sid = opened.getString("sid")
        val atr = opened.optString("atr")
        try {
            val send = Transceiver(RawTransport { cmd -> agentExchange(sid, cmd) })
            return SimChip.read(send, atr, onStage)
        } finally {
            Agent.close(sid)
        }
    }

    // ------------------------------------------------------------------------------------- printing

    /** Receipt text: masked PAN (first 6 + last 4); nothing sensitive in full on paper. */
    fun receiptText(result: ReadResult): String {
        val d = result.dump
        val sb = StringBuilder()
        sb.append("EMVy AR · LAB217\n")
        sb.append("CLIP TOTAL 3 · LECTURA ${result.kind.uppercase()}\n")
        sb.append("--------------------------------\n")
        if (result.kind == "banda") {
            val tracks = result.tracks
            val t1 = tracks.getOrNull(0)?.let { Track.parseTrack1(it) }
            val t2 = tracks.getOrNull(1)?.let { Track.parseTrack2(it) }
            val pan = t2?.pan ?: t1?.pan
            if (pan != null) {
                sb.append("RED      ${Aids.panScheme(pan)}\n")
                sb.append("TARJETA  ${maskPan(pan)}\n")
                sb.append("CADUCA   ${t2?.expiry ?: t1?.expiry ?: ""}\n")
                if (t2 != null) sb.append("SC       ${t2.serviceCode} ${Track.serviceCodeText(t2.serviceCode)}\n")
                sb.append("LUHN     ${if (Track.luhn(pan)) "válido" else "inválido"}\n")
            }
            sb.append("PISTAS   ${tracks.mapIndexed { i, t -> if (t.isNotEmpty()) "T${i + 1}" else null }.filterNotNull().joinToString(" ")}\n")
        } else {
            val app = d.applications.firstOrNull()
            val ch = app?.cardholder ?: emptyMap()
            sb.append("RED      ${app?.scheme?.ifEmpty { null } ?: ch["pan"]?.let { Aids.panScheme(it) } ?: "?"}\n")
            ch["pan"]?.let { sb.append("TARJETA  ${maskPan(it)}\n") }
            (ch["expiry"] ?: ch["expiry_track2"])?.let { sb.append("CADUCA   $it\n") }
            ch["cardholder"]?.takeIf { it.isNotEmpty() }?.let { sb.append("TITULAR  $it\n") }
            app?.let {
                sb.append("AID      ${it.aid}\n")
                if (it.label.isNotEmpty()) sb.append("APP      ${it.label}\n")
                it.getData["9F36"]?.let { v -> sb.append("ATC      ${Hex.bytesOrNull(v)?.let { b -> Hex.of(b) } ?: v}\n") }
                it.getData["9F17"]?.let { v -> sb.append("PIN TRY  ${Hex.bytesOrNull(v)?.let { b -> Hex.of(b) } ?: v}\n") }
                sb.append("REG      ${it.records.size}  GETDATA ${it.getData.size}\n")
            }
            d.atr.takeIf { it.isNotEmpty() }?.let { sb.append("ATR/ATS  ${it.take(32)}${if (it.length > 32) "…" else ""}\n") }
        }
        sb.append("--------------------------------\n")
        sb.append("Solo tarjetas propias · Lab217\n")
        return sb.toString()
    }

    fun maskPan(pan: String): String {
        val p = pan.filter { it.isDigit() }
        if (p.length < 8) return "•".repeat(p.length)
        val head = p.take(6)
        val tail = p.takeLast(4)
        return (head + "•".repeat(maxOf(0, p.length - 10)) + tail).chunked(4).joinToString(" ")
    }

    /**
     * Profile sweep over one AID: opens a session, reads the application once per terminal
     * profile and reports what changed. Same commands as a normal read, asked several times
     * with a different terminal identity each round.
     */
    fun sweepProfiles(
        aid: String,
        contactless: Boolean,
        settings: Settings = Settings(),
        onStage: (String) -> Unit,
    ): Sweep.Result {
        onStage("ABRIENDO LECTOR…")
        val opened = try {
            if (contactless) Agent.open("picc", waitMs = 25_000) else Agent.open("icc")
        } catch (e: Agent.Down) {
            throw Failure(downMessage(e))
        }
        if (!opened.optBoolean("ok")) {
            throw Failure("No se pudo abrir el lector para el barrido: ${opened.optString("error")}")
        }
        val sid = opened.getString("sid")
        try {
            val send = Transceiver(RawTransport { cmd -> agentExchange(sid, cmd) }, ArrayList())
            return Sweep.run(
                aid = aid,
                base = settings.profileMap(),
                onStep = { name -> onStage("PERFIL: ${name.uppercase()}") },
                read = { profile ->
                    try {
                        Emv.exploreApplication(
                            send, aid, profile, source = "sweep",
                            getData = settings.getDataSweep, wantLog = false, sweep = false,
                        ).app
                    } catch (_: Exception) {
                        null
                    }
                },
            )
        } finally {
            Agent.close(sid)
        }
    }
}
