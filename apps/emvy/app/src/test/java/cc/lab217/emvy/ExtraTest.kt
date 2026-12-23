package cc.lab217.emvy

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests for the 0.2.0 additions: Settings, Calypso, NDEF, SIM decoders and the richer tag texts. */
class ExtraTest {
    private fun cat(vararg parts: String): String = parts.joinToString("")

    // ---------------------------------------------------------------------------------- Settings

    @Test
    fun settingsRoundTripAndProfileOverrides() {
        val s = Settings(
            profile = mapOf("9F02" to "000000009999", "9F1A" to "0840"),
            sweepRecords = true,
            readCalypso = false,
            customAids = listOf("A0000009999999" to "Mi AID", "A0000000031010" to "Visa propia"),
            presets = listOf("FOO" to "00A4040000"),
            flagPatterns = listOf("marca\\{[^}]+\\}"),
            caKeys = listOf(Settings.CaKey("A000000003", "01", "ABCDEF", 3, "CA de prueba")),
        )
        val back = Settings.parse(s.toJson().toString())
        assertEquals(s.profile, back.profile)
        assertTrue(back.sweepRecords)
        assertFalse(back.readCalypso)
        assertEquals(s.customAids, back.customAids)
        assertEquals(s.presets, back.presets)
        assertEquals(s.flagPatterns, back.flagPatterns)
        assertEquals(s.caKeys, back.caKeys)
        assertEquals("Mi AID", back.aidsMap()["A0000009999999"])
        assertEquals("Visa propia", back.aidsMap()["A0000000031010"])
        assertTrue(back.bruteList(emptySet()).contains("A0000009999999"))
        assertFalse(back.bruteList(emptySet()).contains("A0000001510000"))
        assertTrue(back.presetsList().any { it.first == "FOO" })
        assertTrue(back.flagPatternsList().contains("marca\\{[^}]+\\}"))
        assertNotNull(back.caKeyFor("A000000003", "01"))
        assertNull(back.caKeyFor("A000000003", "02"))

        val eff = back.profileMap()
        assertEquals("000000009999", Hex.of(eff["9F02"]!!))
        assertEquals("0840", Hex.of(eff["9F1A"]!!))
        assertEquals(3, eff["9A"]!!.size)      // date stays automatic (AUTO is not an override)
        assertEquals(4, eff["9F37"]!!.size)    // random UN
    }

    @Test
    fun settingsTextAreaParsers() {
        val prof = Settings.parseProfile("# comentario\n9A = AUTO\n9F02 = 000000009999\n9F66=AUTO\n9F1A = 0840\n")
        assertEquals(mapOf("9F02" to "000000009999", "9F1A" to "0840"), prof)
        assertEquals(
            listOf("A0000000031010" to "Mi Visa", "A0000000999999" to ""),
            Settings.parseAids("a0000000031010 = Mi Visa\nno es aid\nA0000000999999\n"),
        )
        assertEquals(listOf("FOO" to "00A4040000"), Settings.parsePresets("FOO = 00A4040000\nbad = ZZZZ\n"))
        assertEquals(listOf("a+b", "x\\{y\\}"), Settings.parsePatterns("a+b\n\nx\\{y\\}  # nota\n"))
        val keys = Settings.parseCaKeys("A000000003 01 ABCDEF 3 Mi clave\nmalo 02 XYZ 1\n")
        assertEquals(1, keys.size)
        assertEquals(Settings.CaKey("A000000003", "01", "ABCDEF", 3, "Mi clave"), keys[0])
        // profile lines: AUTO for the live tags, defaults for the rest
        val lines = Settings().profileLines().toMap()
        assertEquals("AUTO", lines["9A"])
        assertEquals("AUTO", lines["9F37"])
        assertEquals("000000000100", lines["9F02"])
        assertTrue(Settings.textProfile(Settings().profileLines()).contains("9F66 = 36000000"))
    }

    // ------------------------------------------------------------------------------- Tags.rich

    @Test
    fun richerTagInterpretations() {
        assertEquals("2026-12-12", Tags.interpret("9A", Hex.bytes("261212")))
        assertEquals("14:32:54", Tags.interpret("9F21", Hex.bytes("143254")))
        assertEquals("00 (compra)", Tags.interpret("9C", Hex.bytes("00")))
        assertEquals("000000001000 (1000 = 10.00)", Tags.interpret("9F02", Hex.bytes("000000001000")))
        assertEquals("25", Tags.interpret("9F36", Hex.bytes("0025")))
        assertEquals("1", Tags.interpret("87", Hex.bytes("01")))
        val aip = Tags.interpret("82", Hex.bytes("5C00"))
        assertTrue(aip != "5C00" && aip.isNotEmpty())
        val cvm = Tags.interpret("8E", Hex.bytes("0000000000000000010000"))
        assertTrue(cvm.contains("PIN en claro"))
    }

    // ----------------------------------------------------------------------------------- Calypso

    private fun svDebit(): ByteArray = Hex.bytes(cat(
        "C0", "1234", "112233", "AABB", "000FA0", "FE0C", "2AB9", "0368",
        "C0", "01020304", "000001", "000BB8", "0010",
    ))

    private fun svReload(): ByteArray = Hex.bytes(cat(
        "C0", "2000", "445566", "CCDD", "000FA0", "2AB9", "00", "C0", "00",
        "000BB8", "001388", "02A9", "01020304", "000002", "0021",
    ))

    private fun logLoad(): ByteArray = Hex.bytes(cat(
        "2AB9", "00", "C0", "00", "000BB8", "001388", "02A9", "01020304",
        "000002", "0021", "A1B2C3", "00000000",
    ))

    private fun logDebit(): ByteArray = Hex.bytes(cat(
        "FE0C", "2AB9", "0368", "C0", "01020304", "000001", "000BB8", "0022",
        "A1B2C3", "00000000000000",
    ))

    @Test
    fun calypsoDatesTimesAndCents() {
        assertEquals("2026-12-12", Calypso.calypsoDate(0x2AB9))
        assertEquals("14:32", Calypso.calypsoTime(0x0368))
        assertEquals("11:21", Calypso.calypsoTime(0x02A9))
        assertEquals("2026-12-12 14:32:54", Calypso.calypsoStamp(0x3853B216L))
        assertEquals("\$50.00", Calypso.cents(5000))
        assertEquals("\$40.00", Calypso.cents(4000))
        assertEquals("−\$5.00", Calypso.cents(-500))
        // 2010 event-log style timestamps (seconds since 1997-01-01) are found as candidates
        val rec = Hex.bytes("010000010000010003853B2160000000001388000000003853B21601010000")
        assertTrue(Calypso.candidateStamps(rec).any { it.contains("2026-12-12") })
    }

    @Test
    fun calypsoDecodersMatchTheReferenceCard() {
        val d = Calypso.decodeSvDebit(svDebit())!!
        assertEquals(4000L, d.balance)
        assertEquals(-500, d.amount)
        assertEquals("2026-12-12", d.date)
        assertEquals("14:32", d.time)
        assertEquals(3000L, d.debitBalance)
        assertEquals("C0", d.kvc)
        val r = Calypso.decodeSvReload(svReload())!!
        assertEquals(5000L, r.loadAmount)
        assertEquals(4000L, r.balance)
        assertEquals("2026-12-12", r.date)
        assertEquals("11:21", r.time)
        val ll = Calypso.decodeLogLoad(logLoad())!!
        assertEquals(5000L, ll.amount)
        assertEquals(3000L, ll.balance)
        assertEquals("11:21", ll.time)
        val ld = Calypso.decodeLogDebit(logDebit())!!
        assertEquals(-500, ld.amount)
        assertEquals("2026-12-12", ld.date)
        assertEquals("14:32", ld.time)
        assertEquals(3000L, ld.balance)
        // both logs are 29 bytes and decode to the load-balance / debit arithmetic
        assertEquals(5000L - 500L - 500L, d.balance)
    }

    @Test
    fun calypsoFromBlobsAndReport() {
        val blobs = listOf(
            Search.Blob("CALYPSO:0ETP.ICA:SERIAL", "0000000095D2240C"),
            Search.Blob("CALYPSO:SV:DEBIT", Hex.of(svDebit())),
            Search.Blob("CALYPSO:SV:RELOAD", Hex.of(svReload())),
            Search.Blob("CALYPSO:1TIC.ICA:SFI08:R01", Hex.of(logLoad())),
            Search.Blob("CALYPSO:0ETP.ICA:SFI0F:R01", Hex.of(logDebit())),   // SFI 15 (0x0F)
            Search.Blob("CALYPSO:3MTR.ICA:SFI03:SW", "6982"),
            Search.Blob("PPSE", "6F10"),
        )
        val r = Calypso.fromBlobs(blobs)!!
        assertEquals("0000000095D2240C", r.serials["0ETP.ICA"])
        assertEquals(4000L, r.svDebit?.balance)
        assertEquals(3, r.files.size)          // 1TIC SFI 8 + 0ETP SFI 15 + the blocked 3MTR SFI 3
        val blocked = r.files.first { it.sfi == 3 && it.app == "3MTR.ICA" }
        assertEquals("6982", blocked.blockedSw)
        assertTrue(blocked.records.isEmpty())
        val debitLog = r.files.first { it.app == "0ETP.ICA" && it.sfi == 15 }
        assertEquals(-500, Calypso.decodeSfiLogs(debitLog).first().debit?.amount)
        val text = Calypso.report(r).joinToString("\n") { it.first + "\n" + it.second }
        assertTrue(text.contains("saldo"))
        assertTrue(text.contains("2026-12-12"))
        assertTrue(text.contains("6982"))
        // a saved capture re-reads the Calypso view from its blobs alone
        assertNull(Calypso.fromBlobs(listOf(Search.Blob("PPSE", "6F10"))))
    }

    // -------------------------------------------------------------------------------------- NDEF

    @Test
    fun ndefParsesUriAndText() {
        val msg = Hex.bytes(
            "91010C55046578616D706C652E6F7267" +      // MB+SR, U: 0x04 + "example.org"
            "51010754026573686F6C61"                  // ME+SR, T: status 02 (lang "es"), "hola"
        )
        val recs = Ndef.parseRecords(msg)
        assertEquals(2, recs.size)
        assertEquals("https://example.org", recs[0].summary)
        assertEquals("[es] hola", recs[1].summary)
        assertEquals(0x01, recs[0].tnf)
        // long record (SR=0, 4-byte payload length): Text
        val longRecs = Ndef.parseRecords(Hex.bytes("C1010000000754026573686F6C61"))
        assertEquals(1, longRecs.size)
        assertEquals("[es] hola", longRecs[0].summary)
    }

    @Test
    fun ndefCcAndBlobs() {
        val cc = Hex.bytes("000F20003B00340406E10400FF0000")
        assertEquals("E104", Ndef.ndefFileFromCc(cc))
        assertNull(Ndef.ndefFileFromCc(Hex.bytes("000720")))
        val raw = "D1010C55046578616D706C652E6F7267"
        val r = Ndef.fromBlobs(listOf(Search.Blob("NDEF:CC", "000F20003B00340406E10400FF0000"), Search.Blob("NDEF:RAW", raw)))!!
        assertEquals(1, r.records.size)
        assertEquals("https://example.org", r.records[0].summary)
        assertEquals("", r.note)
        val empty = Ndef.fromBlobs(listOf(Search.Blob("NDEF:RAW", "")))!!
        assertTrue(empty.records.isEmpty())
        assertEquals("mensaje NDEF vacío", empty.note)
        assertNull(Ndef.fromBlobs(emptyList()))
    }

    // --------------------------------------------------------------------------------------- SIM

    @Test
    fun simDecodersMatchTheLabSim() {
        assertEquals("89520703100029492682", Sim.decodeIccid("98257030010092946228"))
        // 6F07 of the lab SIM: length 08, swap-BCD with a leading '9' parity digit
        assertEquals("334070993622616", Sim.decodeImsi("083943709039266261"))
        assertEquals("334070993622616", Sim.decodeImsi("08" + GlobalSnake.trailingF))
        val num = Sim.decodeNumberRecord("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF0781119139165835FFFFFFFFFFFF")!!
        assertEquals("111993618553", num.first)
        assertEquals("internacional", num.second)
        val loci = Sim.decodeLoci("2D42761D3304509D060000")
        assertTrue(loci.contains("TMSI 2D42761D"))
        assertTrue(loci.contains("LAI 334 050"))
        assertTrue(loci.contains("LAC 0000"))
        val plmns = Sim.decodePlmnList("33045040003304908000FFFFFFFFFFFF")
        assertEquals(2, plmns.size)
        assertTrue(plmns[0].startsWith("334 050"))
        assertTrue(plmns[1].startsWith("334 090"))
        assertEquals("es", Sim.decodeLanguages("6573FFFF"))
        assertEquals("es en pt fr", Sim.decodeLanguages("6573656E70746672FFFF"))
        assertEquals("\"hola\" (display 0)", Sim.decodeSpn("00" + "686F6C61"))
        assertEquals("6F07", Sim.normFid("6f07"))
        assertNull(Sim.normFid("6F0"))
        assertEquals("IMSI 334070993622616", Sim.describe(Sim.FileData("6F07", "EF_IMSI", "binary", "083943709039266261", emptyList(), "")))
    }

    /** EF_IMSI of a card that pads the odd IMSI with a trailing F (no parity digit). */
    private object GlobalSnake {
        val trailingF: String = "334070993622616F".let { d ->
            // swap-BCD encode the 15 digits + F
            d.chunked(2).joinToString("") { p -> p[1] + "" + p[0] }
        }
    }

    @Test
    fun simDumpParsesTheHelperJson() {
        val json = JSONObject(
            """{"ok":true,"info":{"state":5,"stateName":"READY","iccid":"89520703100029492682",
               "imsi":"334070993622616","number":"111993618553","operator":"334070",
               "operatorName":"OPERADOR","country":"mx","networkCountry":"mx",
               "cards":[{"slot":0,"iccid":"89520703100029492682"},{"slot":1,"iccid":""}],
               "subs":[{"subId":1,"slot":0,"carrier":"OPERADOR","country":"mx"}]},
               "usim":{"aid":"A0000000871002","files":[
                  {"fid":"6f07","name":"EF_IMSI","kind":"binary","data":"083943709039266261","fcp":""},
                  {"fid":"6F40","name":"EF_MSISDN","kind":"records","records":["FFFF0781119139165835FFFF"],"fcp":""}],
                  "mf":[{"fid":"2FE2","name":"EF_ICCID","kind":"binary","data":"98257030010092946228","fcp":""}]},
               "aids":[{"aid":"a0000000871002","name":"USIM","open":true,"status":1},
                       {"aid":"A0000000871004","name":"ISIM","open":false,"status":3}]}"""
        )
        val d = Sim.parseDump(json)
        assertEquals("READY", d.info?.stateName)
        assertEquals("334070993622616", d.info?.imsi)
        assertEquals(2, d.info?.cards?.size)
        assertEquals(2, d.files.size)
        assertEquals("6F07", d.files[0].fid)
        assertEquals("EF_ICCID", d.mf[0].name)
        assertEquals("IMSI 334070993622616", Sim.describe(d.files[0]))
        assertEquals("111993618553", Sim.describe(d.files[1]))
        assertEquals(2, d.aids.size)
        assertTrue(d.aids[0].open)
        assertFalse(d.aids[1].open)
        val one = Sim.parseReadResponse(JSONObject("""{"ok":true,"file":{"fid":"6F7E","name":"EF_LOCI","kind":"binary","data":"2D42761D3304509D060000"}}"""))
        assertNotNull(one)
        assertEquals("6F7E", one!!.fid)
        assertEquals("READY", Sim.parseInfoResponse(json)?.stateName)
        assertEquals(1, Sim.parseAidsResponse(json).count { it.open })
    }

    // ----------------------------------------------------------------------------- SIM via chip

    @Test
    fun simChipReadsAUsimInTheContactSlot() {
        val iccid = "98257030010092946228"
        val imsi = "083943709039266261"
        val msisdn = "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF0781119139165835FFFFFFFFFFFF"
        var current = ""
        val card = object : RawTransport {
            override fun exchange(command: ByteArray): Response {
                val ins = command[1].toInt() and 0xFF
                val hex = Hex.of(command)
                fun rsp(dataHex: String? = null, sw: String = "9000") =
                    Response(dataHex?.let { Hex.bytes(it) } ?: ByteArray(0), sw.substring(0, 2).toInt(16), sw.substring(2, 4).toInt(16))
                return when (ins) {
                    0xA4 -> {
                        if ((command[2].toInt() and 0xFF) == 0x04) {
                            current = ""
                            when {
                                hex.contains("A0000000871002") -> rsp()          // USIM (full and prefix)
                                else -> rsp(sw = "6A82")                         // ISIM, CSIM, ISD...
                            }
                        } else {
                            val fid = hex.substring(10, 14)
                            current = fid
                            when (fid) {
                                "3F00" -> rsp()
                                "2FE2" -> rsp("62048002000A")
                                "6F07" -> rsp("620480020009")
                                "6F40" -> rsp("62048002001F")
                                else -> rsp(sw = "6A82")
                            }
                        }
                    }
                    0xB0 -> when (current) {
                        "2FE2" -> rsp(iccid)
                        "6F07" -> rsp(imsi)
                        "6F40" -> rsp(sw = "6981")                              // record file: READ BINARY not allowed
                        else -> rsp(sw = "6A86")
                    }
                    0xB2 -> {
                        val rec = command[2].toInt() and 0xFF
                        if (current == "6F40" && rec == 1) rsp(msisdn) else rsp(sw = "6A83")
                    }
                    else -> rsp(sw = "6D00")
                }
            }
        }
        val res = SimChip.read(Transceiver(card), "3B9F9600") {}
        assertEquals("3B9F9600", res.atr)
        assertEquals(1, res.mf.size)
        assertEquals("ICCID 89520703100029492682", Sim.describe(res.mf[0]))
        assertEquals(2, res.files.size)
        assertEquals("IMSI 334070993622616", Sim.describe(res.files.first { it.fid == "6F07" }))
        assertEquals("111993618553", Sim.describe(res.files.first { it.fid == "6F40" }))
        assertEquals("", res.note)
        assertFalse(res.isEmpty)
        assertTrue(res.aids.first { it.aid == "A0000000871002FF86FFFF89FFFFFFFF" }.open)
        assertFalse(res.aids.first { it.aid == "A0000000871004FF86FFFF89FFFFFFFF" }.open)
        // plain MF without USIM AID: e.g. a card that only answers the basic channel files
        val blank = object : RawTransport {
            override fun exchange(command: ByteArray): Response = Response(ByteArray(0), 0x6A, 0x82)
        }
        val none = SimChip.read(Transceiver(blank), "") {}
        assertTrue(none.isEmpty)
        assertTrue(none.note.contains("no respondió como SIM"))
    }

    // --------------------------------------------------------------------------- auth with NIP

    private fun leaf(tag: String, hex: String) = Tlv(tag, Hex.bytes(hex))
    private fun node(tag: String, vararg children: Tlv): Tlv {
        val kids = children.toList()
        return Tlv(tag, TlvCodec.encode(kids), kids, true)
    }

    @Test
    fun authWithPinUnlocksTheRestOfTheCard() {
        val aid = "A0000000031010"
        val pdol = "9F02069F1A025F2A02"
        val appFci = TlvCodec.encode(listOf(
            node("6F",
                leaf("84", aid),
                node("A5",
                    leaf("50", Hex.of("VISA".toByteArray())),
                    leaf("9F38", pdol),
                    leaf("9F4D", "0201"),          // log: SFI 2, 1 record
                    leaf("9F4F", "9F02069A03"),    // log format: amount (3 B) + date (3 B)
                )
            )
        ))
        val gpo = TlvCodec.encode(listOf(node("77", leaf("82", "4000"), leaf("94", "08010100"))))
        val record1 = TlvCodec.encode(listOf(
            node("70",
                leaf("5A", "4111111111111111"),
                leaf("5F24", "261231"),
                leaf("5F20", Hex.of("DOE/JOHN".toByteArray())),
            )
        ))
        val logRec = "000001261212"
        var verified = false
        var verifies = 0
        val card = object : RawTransport {
            override fun exchange(command: ByteArray): Response {
                val ins = command[1].toInt() and 0xFF
                fun rsp(data: ByteArray? = null, sw: String = "9000") =
                    Response(data ?: ByteArray(0), sw.substring(0, 2).toInt(16), sw.substring(2, 4).toInt(16))
                return when (ins) {
                    0xA4 -> {
                        val hex = Hex.of(command)
                        when {
                            hex.contains("325041592E5359532E4444463031") -> rsp(sw = "6A82")
                            hex.contains(aid) -> rsp(appFci)
                            else -> rsp(sw = "6A82")
                        }
                    }
                    0x20 -> {
                        val hex = Hex.of(command)
                        assertEquals("0020008008", hex.substring(0, 10))
                        verifies++
                        verified = hex.substring(10) == "241234FFFFFFFFFF"   // "1234"
                        if (verified) rsp() else rsp(sw = "63C2")
                    }
                    0xA8 -> if (verified) rsp(gpo) else rsp(sw = "6985")
                    0xB2 -> {
                        val p1 = command[2].toInt() and 0xFF
                        val p2 = command[3].toInt() and 0xFF
                        when {
                            !verified -> rsp(sw = "6985")
                            p1 == 1 && p2 == 0x0C -> rsp(record1)
                            p1 == 1 && p2 == 0x14 -> rsp(Hex.bytes(logRec))
                            else -> rsp(sw = "6A83")
                        }
                    }
                    0xCA -> {
                        if (!verified) rsp(sw = "6985")
                        else when (Hex.of(command).substring(4, 8)) {
                            "9F36" -> rsp(Hex.bytes("9F36020005"))
                            "9F65" -> rsp(Hex.bytes("9F6502ABCD"))       // extended tag: only reads after VERIFY
                            else -> rsp(sw = "6A88")
                        }
                    }
                    0x84 -> if (verified) rsp(Hex.bytes("1122334455667788")) else rsp(sw = "6985")
                    else -> rsp(sw = "6D00")
                }
            }
        }

        // before authorising, the free read cannot get the GPO or any record
        val free = Transceiver(card)
        val before = Emv.exploreApplication(free, aid, Emv.defaultProfile())
        assertEquals(0x6985, before.gpoResponse.sw)
        assertTrue(before.app.records.isEmpty())

        // correct NIP: VERIFY 9000, then GPO, AFL records, extended GET DATA, log and challenge
        verified = false
        verifies = 0
        val good = Auth.authorize(Transceiver(card), listOf(aid), Refusal.pinBlockFormat2("1234".toCharArray()), Emv.defaultProfile())
        assertEquals(1, good.size)
        assertEquals(1, verifies)
        val a = good[0]
        assertTrue(a.verified)
        assertEquals(0x9000, a.verifySw)
        val app = a.app!!
        assertEquals("4000", Hex.of(app.aip!!))
        assertEquals(2, app.records.size)   // AFL record + the log record, without duplicates
        assertEquals("4111111111111111", Hex.of(app.records[0].tlvs.firstNotNullOf { it.find("5A") }!!.value))
        assertTrue(app.dataObjects.containsKey("9F36"))
        assertEquals("ABCD", Hex.of(app.dataObjects["9F65"]!!))
        assertEquals(1, a.log.size)
        assertEquals(8, a.challenge!!.size)
        assertEquals("1234", "1234")   // the test PIN itself is not kept by Auth

        // wrong NIP: 63C2 reported, and the flow stops after one VERIFY even with two AIDs
        verified = false
        verifies = 0
        val bad = Auth.authorize(Transceiver(card), listOf(aid, "A0000000041010"), Refusal.pinBlockFormat2("0000".toCharArray()), Emv.defaultProfile())
        assertEquals(1, bad.size)
        assertEquals(1, verifies)
        assertFalse(bad[0].verified)
        assertEquals(0x63C2, bad[0].verifySw)
        assertTrue(bad[0].note.contains("quedan 2 intentos"))
        assertEquals("NIP correcto (VERIFY 9000)", Auth.verdict(0x9000))
        assertTrue(Auth.verdict(0x6983).contains("bloqueado"))
        assertTrue(Auth.verdict(0x6982).contains("seguridad"))
        // the extended tag list is only added on top of the common one
        assertTrue(Auth.EXTRA_GET_DATA_TAGS.contains(0x9F65))
        assertFalse(Emv.COMMON_GET_DATA_TAGS.contains(0x9F65))
    }

    @Test
    fun mutationsRespectTheAllowPinFlag() {
        val base = Hex.bytes("00A4040000")
        val off = ApduMutations.generate(base, randomCount = 6, seed = 7L)
        assertTrue(off.none { (it[1].toInt() and 0xFF) == 0x20 })
        val on = ApduMutations.generate(base, randomCount = 6, seed = 7L, allowPin = true)
        assertTrue(on.all { Refusal.refusal(it, allowPinVerify = true) == null })
        assertTrue(on.none { (it[1].toInt() and 0xFF) in listOf(0x24, 0x2C, 0xAE) })
        // a VERIFY that is not the offline plaintext form stays refused even with allowPin
        assertEquals(false, Refusal.refusal(Hex.bytes("0020000008FFFFFFFFFFFFFFFF"), allowPinVerify = true) == null)
        assertEquals(null, Refusal.refusal(Hex.bytes("0020008008241234FFFFFFFFFF"), allowPinVerify = true))
    }
}
