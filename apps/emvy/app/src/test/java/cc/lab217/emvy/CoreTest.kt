package cc.lab217.emvy

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    // ------------------------------------------------------------------------------ TLV / DOL

    @Test
    fun tlvParsesNestedAndLongLengths() {
        val inner = TlvCodec.encode(listOf(
            Tlv("82", Hex.bytes("4000")),
            Tlv("94", Hex.bytes("08010100")),
        ))
        val gpo = Tlv("77", inner)
        val bytes = TlvCodec.encode(listOf(gpo))
        val parsed = TlvCodec.parse(bytes)
        assertEquals(1, parsed.size)
        assertEquals("77", parsed[0].tag)
        assertTrue(parsed[0].constructed)
        assertEquals(2, parsed[0].children.size)
        assertEquals("82", parsed[0].find("82")?.tag)
        assertEquals("4000", Hex.of(parsed[0].find("82")!!.value))

        // long-form length (0x81 xx)
        val long = ByteArray(130) { 0xAB.toByte() }
        val enc = TlvCodec.encode(listOf(Tlv("9F7F", long)))
        assertEquals("9F7F", Hex.of(enc.copyOfRange(0, 2)))
        assertEquals(0x81, enc[2].toInt() and 0xFF)
        assertEquals(130, enc[3].toInt() and 0xFF)
        val back = TlvCodec.parse(enc)
        assertEquals(130, back[0].value.size)
    }

    @Test
    fun tlvSkipsPaddingAndHandlesConstructedFromTagByte() {
        val parsed = TlvCodec.parse(Hex.bytes("00 5A 02 1122 FF 9F36 02 0007".replace(" ", "")))
        assertEquals(2, parsed.size)
        assertEquals("5A", parsed[0].tag)
        assertEquals("9F36", parsed[1].tag)
        assertTrue(Tags.isConstructed("77"))
        assertFalse(Tags.isConstructed("5A"))
    }

    @Test
    fun dolBuildsFromProfileAndPadsUnknown() {
        val dol = TlvCodec.parseDolHex("9F02069F1A025F2A02")
        val built = TlvCodec.buildDol(dol, mapOf("9F02" to Hex.bytes("000000000100"), "9F1A" to Hex.bytes("0484")))
        assertEquals("00000000010004840000", Hex.of(built))
    }

    // ---------------------------------------------------------------------------------- APDU

    @Test
    fun transceiverResolves61xxAnd6Cxx() {
        val replies = ArrayDeque(listOf(
            Hex.bytes("6C05"),           // Le incorrecto: reintenta con Le=05
            Hex.bytes("6F030000009000"), // 6F 03 00 00 00 90 00 tras el reintento
        ))
        val t = Transceiver(RawTransport { replies.removeFirst().let { r ->
            Response(r.copyOfRange(0, r.size - 2), r[r.size - 2].toInt() and 0xFF, r[r.size - 1].toInt() and 0xFF)
        } })
        val r = t.send(Hex.bytes("00A4040000"))
        assertEquals(0x9000, r.sw)
        assertEquals("6F03000000", Hex.of(r.data))
        assertEquals(2, t.transcript.size)
    }

    @Test
    fun cardGateMatchesSharedPolicy() {
        assertNull(Refusal.refusal(Hex.bytes("00A404000E325041592E5359532E444446303100")))
        assertNull(Refusal.refusal(Hex.bytes("80A8000002830000")))
        assertNotNull(Refusal.refusal(Hex.bytes("0020008008241234FFFFFFFFFF")))          // PIN by default refused
        assertNull(Refusal.refusal(Hex.bytes("0020008008241234FFFFFFFFFF"), allowPinVerify = true))
        assertNotNull(Refusal.refusal(Hex.bytes("0024008008241234FFFFFFFFFF"), allowPinVerify = true)) // CHANGE never
        assertNotNull(Refusal.refusal(Hex.bytes("00AE0000")))                             // GENERATE AC refused
        assertNotNull(Refusal.refusal(Hex.bytes("0088000000")))                           // INTERNAL AUTH refused
        assertEquals("241234FFFFFFFFFF", Hex.of(Refusal.pinBlockFormat2("1234".toCharArray())))
        assertEquals("2512345FFFFFFFFF", Hex.of(Refusal.pinBlockFormat2("12345".toCharArray())))
    }

    // --------------------------------------------------------------------------------- tracks

    @Test
    fun tracksParseFromStringsAndEmvTag() {
        val t1 = Track.parseTrack1("%B4111111111111111^DOE/JOHN^26123110000000000000000000000000000000000000000000000000000000000000000000000000?")
        assertNotNull(t1)
        assertEquals("4111111111111111", t1!!.pan)
        assertEquals("DOE/JOHN", t1.name)
        assertEquals("2612", t1.expiry)
        assertEquals("311", t1.serviceCode)

        val t2 = Track.parseTrack2(";4111111111111111=26123111234567890?")
        assertNotNull(t2)
        assertEquals("4111111111111111", t2!!.pan)
        assertEquals("2612", t2.expiry)
        assertEquals("311", t2.serviceCode)
        assertTrue(Track.luhn("4111111111111111"))
        assertFalse(Track.luhn("4111111111111112"))

        val emv = Track.parseTrack2Emv(Hex.bytes("4111111111111111D26123110000000000"))
        assertNotNull(emv)
        assertEquals("2612", emv!!.expiry)
        assertEquals("311", emv.serviceCode)
        assertTrue(Track.serviceCodeText("221").contains("chip"))
        assertTrue(Track.serviceCodeText("101").contains("SIN chip"))
        assertEquals("Visa", Aids.panScheme("4111111111111111"))
        assertEquals("Mastercard", Aids.panScheme("5555555555554444"))
        assertEquals("American Express", Aids.panScheme("378282246310005"))
    }

    // -------------------------------------------------------------------------- bits / CVM / ODA

    @Test
    fun bitsAndCvmAndOda() {
        val aip = Bits.decodeAip(Hex.bytes("4000"))
        assertEquals(listOf("SDA soportado"), Bits.setFlags(aip))
        val ttq = Bits.decodeTtq(Hex.bytes("26400000"))
        assertTrue(Bits.setFlags(ttq).contains("CVM requerido"))

        val cvm = Cvm.parseList(Hex.bytes("0000000000000000" + "1F00" + "5E03" + "0203"))
        assertNotNull(cvm)
        assertEquals(3, cvm!!.rules.size)
        assertEquals(0x1F, cvm.rules[0].code)
        assertTrue(cvm.rules[1].applyNextIfFails)
        assertEquals("Siempre", cvm.rules[0].conditionName)
        assertTrue(cvm.risks().any { it.contains("Sin CVM requerido") })
        assertTrue(cvm.risks().any { it.contains("Firma") })

        val oda = Oda.report(listOf(
            Tlv("82", Hex.bytes("4000")),
            Tlv("8F", Hex.bytes("01")),
            Tlv("90", ByteArray(64)),
            Tlv("9F32", Hex.bytes("03")),
            Tlv("93", ByteArray(16)),
        ))
        assertTrue(oda.sdaReady)
        assertFalse(oda.ddaReady)
        assertEquals(1, oda.methodsSupported.size)
        assertTrue(oda.notes.any { it.contains("Solo SDA") })

        val assessment = Analyze.assess(listOf(Tlv("82", Hex.bytes("4000")), Tlv("8E", Hex.bytes("00000000000000001F00"))))
        assertTrue(assessment.findings.any { it.contains("Sin CVM requerido") })
    }

    // --------------------------------------------------------------------------------- search

    @Test
    fun searchFindsFlagsInBlobs() {
        val blob = Search.Blob("test", Hex.of("hola flag{lab217_test} fin".toByteArray()))
        val hits = Search.search(listOf(blob))
        assertTrue(hits.any { it.match == "flag{lab217_test}" })
        assertEquals("test", hits.first().source)
        assertTrue(Search.search(listOf(Search.Blob("x", "00112233"))).isEmpty())
    }

    // -------------------------------------------------------------------------------- mutations

    @Test
    fun mutationsNeverGenerateRefusedCommands() {
        val base = Hex.bytes("00A4040007A000000003101000")
        val a = ApduMutations.generate(base, seed = 42L)
        val b = ApduMutations.generate(base, seed = 42L)
        assertEquals(a.map { Hex.of(it) }, b.map { Hex.of(it) })
        assertTrue(a.none { it.contentEquals(base) })
        assertTrue(a.all { Refusal.refusal(it) == null })
        assertTrue(a.none { (it[1].toInt() and 0xFF) in listOf(0x20, 0x24, 0x2C, 0x88, 0xAE) })
        assertTrue(ApduMutations.generate(Hex.bytes("00A4")).isEmpty())
    }

    // ----------------------------------------------------------------------- CardDump schema

    @Test
    fun cardDumpRoundTripsWithDesktopKeys() {
        val record = Emv.AppRecord(1, 1, Hex.bytes("5A084111111111111111"))
        val app = AppDump(
            aid = "A0000000031010", label = "VISA", scheme = "Visa credit/debit", source = "PPSE",
            aip = "4000", afl = "08010100",
            cardholder = mapOf("pan" to "4111111111111111"),
            records = listOf(record), getData = mapOf("9F36" to "0007"),
        )
        val dump = CardDump(
            atr = "3B6D00", atrInfo = mapOf("via" to "chip"), reader = CardDump.READER,
            applications = listOf(app),
            blobs = listOf(Search.Blob("${app.aid}:FCI", "6F00")),
        )
        val json = dump.toJson()
        assertEquals(setOf("atr", "atr_info", "reader", "applications", "blobs"), json.keys().asSequence().toSet())
        val appJson = json.getJSONArray("applications").getJSONObject(0)
        assertTrue(appJson.has("aid") && appJson.has("label") && appJson.has("scheme") && appJson.has("source"))
        assertTrue(appJson.has("aip") && appJson.has("afl") && appJson.has("cardholder") && appJson.has("records") && appJson.has("get_data"))
        assertEquals(1, appJson.getJSONObject("cardholder").length())
        val text = json.toString(2)
        assertTrue(text.contains("\"reader\": \"Clip_Total_3\""))
        // no extra top-level keys (desktop does CardDump(**json))
        assertEquals(5, JSONObject(text).length())
        val back = CardDump.fromJson(text)
        assertEquals("A0000000031010", back.applications[0].aid)
        assertEquals("4111111111111111", back.applications[0].cardholder["pan"])
        assertEquals("0007", back.applications[0].getData["9F36"])
        assertEquals(10, back.applications[0].records[0].raw.size)
        assertEquals("chip", back.atrInfo["via"])
        assertEquals("6F00", back.blobHex("${app.aid}:FCI"))
    }

    // ---------------------------------------------------------------------------- EMV flow

    private fun leaf(tag: String, hex: String) = Tlv(tag, Hex.bytes(hex))
    private fun node(tag: String, vararg children: Tlv): Tlv {
        val kids = children.toList()
        return Tlv(tag, TlvCodec.encode(kids), kids, true)
    }

    private class ScriptedCard(private val handler: (ByteArray) -> ByteArray?) : RawTransport {
        val commands = ArrayList<String>()
        override fun exchange(command: ByteArray): Response? {
            commands.add(Hex.of(command))
            val rsp = handler(command) ?: return null
            return Response(rsp.copyOfRange(0, rsp.size - 2), rsp[rsp.size - 2].toInt() and 0xFF, rsp[rsp.size - 1].toInt() and 0xFF)
        }
    }

    private fun sw(data: ByteArray, sw: String = "9000"): ByteArray = data + Hex.bytes(sw)

    @Test
    fun fullEmvExplorationOverScriptedCard() {
        val aid = "A0000000031010"
        val ppseFci = TlvCodec.encode(listOf(
            node("6F",
                leaf("84", Hex.of(Aids.PPSE_BYTES)),
                node("A5",
                    node("BF0C",
                        node("61", leaf("4F", aid), leaf("50", Hex.of("VISA".toByteArray())), leaf("87", "01"))
                    )
                )
            )
        ))
        val pdol = "9F02069F1A025F2A029F35019F6604"
        val appFci = TlvCodec.encode(listOf(
            node("6F",
                leaf("84", aid),
                node("A5",
                    leaf("50", Hex.of("VISA".toByteArray())),
                    leaf("9F38", pdol),
                    leaf("9F4D", "0202"),
                )
            )
        ))
        val gpo = TlvCodec.encode(listOf(
            node("77", leaf("82", "4000"), leaf("94", "08010100"))
        ))
        val record1 = TlvCodec.encode(listOf(
            node("70",
                leaf("5A", "4111111111111111"),
                leaf("5F24", "261231"),
                leaf("5F20", Hex.of("DOE/JOHN".toByteArray())),
                leaf("5F34", "01"),
                leaf("8E", "00000000000000001F00"),
            )
        ))
        val logFormat = "9F02065F2A029A039F36029F2701"
        val logRec = "000000005000" + "0484" + "261220" + "0006" + "40"

        val card = ScriptedCard { cmd ->
            val ins = cmd[1].toInt() and 0xFF
            when (ins) {
                0xA4 -> {
                    val sel = Hex.of(cmd)
                    when {
                        sel.contains(Hex.of(Aids.PPSE_BYTES)) -> sw(ppseFci)
                        sel.contains(aid) -> sw(appFci)
                        else -> sw(ByteArray(0), "6A82")
                    }
                }
                0xA8 -> {
                    // GPO: data must be 83 <len> <pdol data> with the PDOL value built from the profile
                    assertTrue(Hex.of(cmd).startsWith("80A80000"))
                    sw(gpo)
                }
                0xB2 -> {
                    val p1 = cmd[2].toInt() and 0xFF
                    val p2 = cmd[3].toInt() and 0xFF
                    when (p2) {
                        0x0C -> if (p1 == 1) sw(record1) else sw(ByteArray(0), "6A83")
                        0x14 -> if (p1 in 1..2) sw(Hex.bytes(logRec)) else sw(ByteArray(0), "6A83")
                        else -> sw(ByteArray(0), "6A82")
                    }
                }
                0xCA -> {
                    val tag = Hex.of(cmd).substring(4, 8)
                    when (tag) {
                        "9F36" -> sw(Hex.bytes("9F36020007"))
                        "9F17" -> sw(Hex.bytes("9F170103"))
                        "9F4F" -> sw(TlvCodec.encode(listOf(Tlv("9F4F", Hex.bytes(logFormat)))))
                        "9F7F" -> sw(TlvCodec.encode(listOf(Tlv("9F7F", ByteArray(42)))))
                        else -> sw(ByteArray(0), "6A88")
                    }
                }
                else -> sw(ByteArray(0), "6D00")
            }
        }
        val send = Transceiver(card)

        val apps = Emv.discover(send, brute = true)
        assertEquals(1, apps.size)
        assertEquals(aid, apps[0].aid)
        assertEquals("VISA", apps[0].label)
        assertEquals("PPSE", apps[0].source)

        val ex = Emv.exploreApplication(send, aid, Emv.defaultProfile(), apps[0].source)
        val app = ex.app
        assertEquals("4000", Hex.of(app.aip!!))
        assertEquals("08010100", Hex.of(app.afl!!))
        assertEquals(3, app.records.size) // 1 AFL record + 2 log records
        val log = ex.log
        assertEquals(2, log.size)
        assertEquals("9F02", log[0].fields[0].tag)
        assertEquals("40", Hex.of(log[1].fields.last().value)) // TC CID in the second log row
        assertEquals("0007", Hex.of(app.dataObjects["9F36"]!!))
        assertEquals("03", Hex.of(app.dataObjects["9F17"]!!))
        assertTrue(app.dataObjects.containsKey("9F4F"))
        assertTrue(app.dataObjects.containsKey("9F7F"))

        val ch = Emv.extractCardholder(app.allTlvs())
        assertEquals("4111111111111111", ch["pan"])
        assertEquals("DOE/JOHN", ch["cardholder"])
        assertEquals("261231", ch["expiry"])
        assertEquals("01", ch["pan_seq"])

        val assessment = Analyze.assess(app.allTlvs())
        assertTrue(Bits.setFlags(assessment.aip).contains("SDA soportado"))
        // Our record has a NoCVM rule only, so the list is reported as such (no finding from 1F00 here
        // would be wrong: 1F 00 IS "No CVM required"), check it was parsed.
        assertNotNull(assessment.cvm)
        assertEquals(0x1F, assessment.cvm!!.rules[0].code)

        // GPO carried the PDOL data: 6 (amount) + 2 (country) + 2 (currency) + 1 (type) + 4 (TTQ) = 15
        val gpoCmd = card.commands.first { it.substring(2, 4) == "A8" }
        assertEquals(4 + 1 + 2 + 15 + 1, gpoCmd.length / 2) // header + Lc + 83 len + PDOL data + Le

        // Reconstruct the TLV list from a dump and check the log decoder works on the stored form
        val recs = app.records
        val fciTlvs = app.fci!!
        val rows = Emv.decodeLog(fciTlvs, app.dataObjects.mapValues { Hex.of(it.value) }, recs)
        assertEquals(2, rows.size)
    }

    @Test
    fun discoveryNeverSelectsGlobalPlatformIsd() {
        val seen = ArrayList<String>()
        val card = ScriptedCard { cmd ->
            when (cmd[1].toInt() and 0xFF) {
                0xA4 -> {
                    val aid = Hex.of(cmd.copyOfRange(5, cmd.size - 1))
                    seen.add(aid)
                    // Even when the ISD would answer 9000, the dictionary must not select it:
                    // on JCOP cards that locks the card until reset and hides every other app.
                    if (aid == "A0000001510000") sw(ByteArray(0), "9000") else sw(ByteArray(0), "6A82")
                }
                else -> sw(ByteArray(0), "6D00")
            }
        }
        val apps = Emv.bruteforceAids(Transceiver(card))
        assertTrue(apps.isEmpty())
        assertFalse(seen.contains("A0000001510000"))
        assertFalse(seen.contains("A00000000101"))
        assertTrue(seen.contains("A0000000031010"))

        // PPSE directory parsing (layout of the real CTF card: 61 -> 4F + 87)
        val fci = TlvCodec.parse(Hex.bytes(
            "6F31840E325041592E5359532E4444463031A51FBF0C1C610C4F07A0000031337010870101610C4F07A0000000031010870102"
        ))
        val found = Emv.appsFromFci(fci, "PPSE")
        assertEquals(listOf("A0000031337010", "A0000000031010"), found.map { it.aid })
        assertEquals(1, found[0].priority)
        assertEquals(2, found[1].priority)
    }

    @Test
    fun selectionFailureIsVisibleButDoesNotCrash() {
        val aid = "A0000000031010"
        val card = ScriptedCard { cmd ->
            when (cmd[1].toInt() and 0xFF) {
                0xA4 -> sw(ByteArray(0), "6A82")
                0xA8 -> sw(ByteArray(0), "6985")
                0xCA -> sw(ByteArray(0), "6A88")
                else -> sw(ByteArray(0), "6D00")
            }
        }
        val send = Transceiver(card)
        val apps = Emv.discover(send, brute = true)
        assertTrue(apps.isEmpty())
        val ex = Emv.exploreApplication(send, aid, Emv.defaultProfile())
        assertTrue(ex.app.source.startsWith("select:"))
        assertEquals(0, ex.app.records.size)
        assertTrue(Emv.sweepRecords(send, maxSfi = 2, maxRec = 2).isEmpty())
    }
}
