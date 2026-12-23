package cc.lab217.emvy

/**
 * SIM/USIM read through the terminal's contact card slot — the same "CHIP" reader used by
 * Chip + NIP. A SIM is an ISO 7816 card: SELECT MF / ADF USIM (or DF_GSM on 2G SIMs) and
 * READ BINARY / READ RECORD give the files the root-side TelephonyManager path reads, decoded
 * with the same [Sim] decoders.
 */
object SimChip {
    class Result(
        val atr: String,
        val files: List<Sim.FileData>,
        val mf: List<Sim.FileData>,
        val aids: List<Sim.AidProbe>,
        val note: String,
    ) {
        val isEmpty: Boolean get() = files.isEmpty() && mf.isEmpty()
    }

    /** AIDs tried to select the USIM application (full name first, then the short prefix). */
    val USIM_AIDS = listOf(
        "A0000000871002FF86FFFF89FFFFFFFF",
        "A0000000871002FF86FFFF89FFFFFFFFFF",
        "A0000000871002",
    )

    /** SELECT-by-name probes shown as "AIDs / applets de la SIM". */
    val AID_PROBES = listOf(
        "A0000000871002FF86FFFF89FFFFFFFF" to "USIM (16 B)",
        "A0000000871002" to "USIM (prefijo)",
        "A0000000871004FF86FFFF89FFFFFFFF" to "ISIM (16 B)",
        "A0000000871004" to "ISIM (prefijo)",
        "A0000000871006FF86FFFF89FFFFFFFF" to "CSIM (16 B)",
        "A000000151000000" to "GlobalPlatform ISD",
    )

    /** Same curated USIM (ADF) file list as the root helper (TS 31.102). */
    val USIM_FILES = listOf(
        "6F05" to "EF_LI", "6F07" to "EF_IMSI", "6F31" to "EF_HPPLMN", "6F38" to "EF_UST",
        "6F3A" to "EF_ADN", "6F3B" to "EF_FDN", "6F3C" to "EF_SMS", "6F40" to "EF_MSISDN",
        "6F42" to "EF_SMSP", "6F43" to "EF_SMSS", "6F46" to "EF_SPN", "6F47" to "EF_SPDI",
        "6F49" to "EF_SDN", "6F61" to "EF_PLMNwAcT", "6F62" to "EF_OPLMNwAcT",
        "6F63" to "EF_HPLMNwAcT", "6F78" to "EF_ACC", "6F7B" to "EF_FPLMN",
        "6F7E" to "EF_LOCI", "6FAD" to "EF_AD",
    )

    private fun selectName(send: Transceiver, aidHex: String): Response =
        send.send(Apdu(0x00, 0xA4, 0x04, 0x00, Hex.bytes(aidHex), le = 0x00))

    /** File size from a FCP (`62 … 80 02 xxxx`). */
    fun fcpSize(fcp: ByteArray): Int {
        fun walk(list: List<Tlv>): Int {
            for (t in list) {
                if (t.tag == "80" && t.value.size in 1..2) {
                    var v = 0
                    for (x in t.value) v = (v shl 8) or (x.toInt() and 0xFF)
                    return v
                }
                val r = walk(t.children)
                if (r >= 0) return r
            }
            return -1
        }
        return walk(TlvCodec.parse(fcp))
    }

    private fun readFile(send: Transceiver, fid: String, name: String): Sim.FileData? {
        var sel = send.send(Apdu(0x00, 0xA4, 0x00, 0x04, Hex.bytes(fid), le = 0x00))
        if (!sel.ok) sel = send.send(Apdu(0x00, 0xA4, 0x00, 0x0C, Hex.bytes(fid), le = 0x00))
        if (!sel.ok) return null
        val fcp = Hex.of(sel.data)
        val size = fcpSize(sel.data)
        if (size in 1..512) {
            val rd = send.send(Hex.bytes("00B00000%02X".format(minOf(size, 255))))
            if (rd.ok && rd.data.isNotEmpty()) return Sim.FileData(fid, name, "binary", Hex.of(rd.data), emptyList(), fcp)
        } else {
            // no FCP: try a plain READ BINARY (the transceiver resolves 6Cxx with the real size)
            val rd = send.send(Hex.bytes("00B0000000"))
            if (rd.ok && rd.data.isNotEmpty() && rd.data.size <= 512) {
                return Sim.FileData(fid, name, "binary", Hex.of(rd.data), emptyList(), fcp)
            }
        }
        val recs = ArrayList<String>()
        for (rec in 1..16) {
            val rd = send.send(Apdu(0x00, 0xB2, rec, 0x04, le = 0x20))
            if (!rd.ok || rd.data.isEmpty()) break
            recs.add(Hex.of(rd.data))
        }
        if (recs.isNotEmpty()) return Sim.FileData(fid, name, "records", "", recs, fcp)
        return Sim.FileData(fid, name, "unreadable", "", emptyList(), fcp)
    }

    /**
     * Reads a SIM sitting in the contact slot over [send]. Order: MF files (ICCID, DIR), then the
     * USIM application (full AID, or DF_GSM 7F20 on a 2G SIM) with the curated files, then the
     * SELECT-by-name probes (they change the selected application, so they go last).
     */
    fun read(send: Transceiver, atr: String, onStage: (String) -> Unit = {}): Result {
        onStage("SIM en ranura: leyendo el MF…")
        val mf = ArrayList<Sim.FileData>()
        val files = ArrayList<Sim.FileData>()
        var adf = false
        if (send.send(Hex.bytes("00A4000C023F00")).ok) {
            for ((fid, name) in listOf("2FE2" to "EF_ICCID", "2F00" to "EF_DIR")) {
                onStage("SIM en ranura: $fid…")
                readFile(send, fid, name)?.let { mf.add(it) }
            }
            onStage("SIM en ranura: seleccionando USIM…")
            for (aid in USIM_AIDS) {
                if (selectName(send, aid).ok) {
                    adf = true
                    break
                }
            }
            if (!adf) adf = send.send(Hex.bytes("00A4000C027F20")).ok   // 2G SIM: DF_GSM
            if (adf) {
                for ((fid, name) in USIM_FILES) {
                    onStage("SIM en ranura: $fid…")
                    readFile(send, fid, name)?.let { files.add(it) }
                }
            }
        }
        val aids = ArrayList<Sim.AidProbe>()
        for ((aid, name) in AID_PROBES) {
            val r = try {
                selectName(send, aid)
            } catch (_: Exception) {
                continue
            }
            aids.add(Sim.AidProbe(aid, name, r.ok, r.sw))
        }
        val note = when {
            mf.isEmpty() && files.isEmpty() ->
                "La tarjeta no respondió como SIM: fallaron SELECT MF, EF_ICCID y el USIM. " +
                    "Comprueba que la SIM esté bien insertada en la ranura del chip (contactos hacia la ranura)."
            !adf -> "Solo se leyeron los ficheros del MF: no se pudo seleccionar ADF USIM ni DF_GSM."
            else -> ""
        }
        return Result(atr, files, mf, aids, note)
    }
}
