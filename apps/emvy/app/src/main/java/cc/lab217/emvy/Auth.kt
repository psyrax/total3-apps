package cc.lab217.emvy

/**
 * "Authorize with NIP": the read-only elevation flow. After selecting an application the card
 * gets ONE offline plaintext VERIFY (`00 20 00 80 08 <ISO 9564-1 format 2 block>`) — the only PIN
 * command the card gate ever allows — and, when the card answers 9000, the application is read
 * again in depth in the same session: GPO, AFL records plus a full record sweep, GET DATA with an
 * extended tag list, the transaction log and GET CHALLENGE.
 *
 * A wrong NIP (63Cx) or a blocked PIN (6983) stops the flow at once: every attempt burns a try on
 * the card. CHANGE/RESET of the PIN and the payment cryptogram commands stay blocked.
 */
object Auth {
    /** GET DATA tags tried only after a successful VERIFY (in addition to Emv.COMMON_GET_DATA_TAGS). */
    val EXTRA_GET_DATA_TAGS: List<Int> = listOf(
        0x9F4C, // ICC dynamic number
        0x9F45, // data authentication code
        0x9F65, 0x9F69, 0x9F6D, 0x9F70, 0x9F71, // proprietary / scheme data
        0x9F75, 0x9F76, 0x9F77, 0x9F78, 0x9F79,
    )

    class AppAuth(
        val aid: String,
        val verifySw: Int,
        val verified: Boolean,
        val note: String,
        val app: Emv.Application?,
        val log: List<Emv.LogEntry>,
        val challenge: ByteArray?,
        val gpoResponse: Response?,
    )

    /** Text for a VERIFY status word. */
    fun verdict(sw: Int): String {
        val h = "%04X".format(sw)
        return when {
            sw == 0x9000 -> "NIP correcto (VERIFY 9000)"
            (sw shr 8) == 0x63 && (sw and 0xF0) == 0xC0 -> {
                val left = sw and 0x0F
                if (left == 0) "NIP incorrecto: PIN bloqueado ($h)"
                else "NIP incorrecto: quedan $left intentos ($h)"
            }
            sw == 0x6983 -> "PIN bloqueado ($h): el VERIFY ya no es posible"
            sw == 0x6982 -> "Estado de seguridad no satisfecho ($h): el NIP en claro no basta"
            sw == 0x6A88 || sw == 0x6A86 || sw == 0x6A80 ->
                "La aplicación rechazó el VERIFY ($h: ${ApduCommands.statusWord(sw shr 8, sw and 0xFF)})"
            else -> "VERIFY respondió $h (${ApduCommands.statusWord(sw shr 8, sw and 0xFF)})"
        }
    }

    /**
     * SELECTs [aid], sends the VERIFY and, on 9000, re-reads the application in depth. Pure over
     * [send] so a scripted card can drive it in tests.
     */
    fun authorizeApp(
        send: Transceiver, aid: String, pinBlock: ByteArray, profile: Map<String, ByteArray>,
        getData: Boolean = true, wantLog: Boolean = true, sweep: Boolean = true,
    ): AppAuth {
        val selected = Emv.selectApplication(send, aid)
        val verify = send.send(ApduCommands.verifyPlain(pinBlock))
        if (!verify.ok) {
            return AppAuth(aid, verify.sw, false, verdict(verify.sw), null, emptyList(), null, null)
        }
        val (gpoResp, afterGpo) = Emv.getProcessingOptions(send, selected, profile)
        var app = Emv.readAflRecords(send, afterGpo)
        if (sweep) app = Emv.mergeRecords(app, Emv.sweepRecords(send))
        if (getData) {
            val data = Emv.getDataSweep(send, Emv.COMMON_GET_DATA_TAGS + EXTRA_GET_DATA_TAGS)
            app = app.withDataObjects(data)
        }
        var log: List<Emv.LogEntry> = emptyList()
        if (wantLog) {
            val pair = Emv.readLog(send, app)
            app = Emv.dedupeRecords(pair.first)
            log = pair.second
        }
        val ch = send.send(ApduCommands.getChallenge())
        val challenge = if (ch.ok && ch.data.isNotEmpty()) ch.data else null
        return AppAuth(aid, verify.sw, true, verdict(0x9000), app, log, challenge, gpoResp)
    }

    /**
     * Tries the NIP on each AID of [aids] in order; stops at the first wrong (63Cx) or blocked
     * (6983) answer so the flow never burns a second try by itself.
     */
    fun authorize(
        send: Transceiver, aids: List<String>, pinBlock: ByteArray, profile: Map<String, ByteArray>,
        getData: Boolean = true, wantLog: Boolean = true, sweep: Boolean = true,
    ): List<AppAuth> {
        val out = ArrayList<AppAuth>()
        for (aid in aids) {
            val r = try {
                authorizeApp(send, aid, pinBlock, profile, getData, wantLog, sweep)
            } catch (_: Exception) {
                continue
            }
            out.add(r)
            if (r.verifySw == 0x6983) break
            if ((r.verifySw shr 8) == 0x63 && (r.verifySw and 0xF0) == 0xC0) break
        }
        return out
    }
}
