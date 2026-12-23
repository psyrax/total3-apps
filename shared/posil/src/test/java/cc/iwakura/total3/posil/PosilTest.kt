package cc.iwakura.total3.posil

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private fun hex(text: String) = text.filter { !it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class CodecTest {
    /** The byte-exact examples of the developer guide (TRANSPORT.md §9, PRINTER.md §7). */
    @Test
    fun framesMatchThePublishedExamples() {
        assertArrayEquals(hex("00000010 04000000 01010000 01000000 01000000"),
            Posil.frame(Posil.SCREEN_STATE, 0x101, ParcelOut().ints(1).toByteArray()))
        assertArrayEquals(hex("00000008 01000000 02010000"), Posil.frame(Posil.GET_SP_STATUS, 0x102))
        assertArrayEquals(hex("0000000C 30000000 03010000 FFFFFFFF"),
            Posil.frame(Posil.PRINTER_CHECK, 0x103, ParcelOut().bytes(null).toByteArray()))
        assertArrayEquals(hex("00000010 31000000 04010000 04000000 410204B0"),
            Posil.frame(Posil.PRINTER_SET_PARAM, 0x104, ParcelOut().bytes(hex("410204B0")).toByteArray()))
        assertArrayEquals(hex("00000018 32000000 08010000 02000000 01000000 01000000 18000000"),
            Posil.frame(Posil.PRINTER_PRINT, 0x108, ParcelOut().int(2).int(1).bytes(byteArrayOf(0x18)).toByteArray()))
        assertArrayEquals(hex("00000010 41000000 0E010000 01000000 00000000"),
            Posil.frame(Posil.PICC_DETECT, 0x10E, ParcelOut().ints(0).toByteArray()))
        assertArrayEquals(hex("00000014 43000000 0F010000 02000000 52000000 00000000"),
            Posil.frame(Posil.PICC_REMOVE, 0x10F, ParcelOut().ints('R'.code, 0).toByteArray()))
        assertArrayEquals(hex("00000020 62000000 0D010000 14000000 00A40400 0E315041 592E5359 532E4444 46303100"),
            Posil.frame(Posil.ICC_APDU, 0x10D, ParcelOut().bytes(hex("00A404000E315041592E5359532E444446303100")).toByteArray()))

        val blackLine = byteArrayOf(0x81.toByte()) + ByteArray(48) { 0xFF.toByte() }
        val frame = Posil.frame(Posil.PRINTER_PRINT, 0x107, ParcelOut().int(2).int(0).bytes(blackLine).toByteArray())
        assertArrayEquals(hex("00000048 32000000 07010000 02000000 00000000 31000000 81FFFFFF"), frame.copyOfRange(0, 28))
        assertEquals(4 + 0x48, frame.size)
        assertArrayEquals(hex("FF000000"), frame.copyOfRange(frame.size - 4, frame.size))
    }

    @Test
    fun publishedRepliesDecode() {
        val connected = Posil.decode(hex("01000000 00100000 01000000 04000000")) { null } as Posil.Message.Event
        assertEquals(Posil.EVENT_CONNECTED, connected.id)
        assertArrayEquals(intArrayOf(4), connected.body.ints)

        val state = Posil.decode(hex("01000000 01100000 03000000")) { null } as Posil.Message.Event
        assertEquals(Posil.SP_READY, state.body.state)

        // A void reply carries 20 trailing bytes on the live daemon; they are ignored.
        val void = Posil.decode(hex("00000000 10010000 00000000 04000000 00000000 00000000 00000000 00000000")) { 33 } as Posil.Message.Reply
        assertEquals(0x110, void.serial)
        assertTrue(PosilClient.Reply(void.error, void.body).ok)

        val noCard = Posil.decode(hex("00000000 0E010000 00000000 02000000 00000000 00000000 41000000 19F30000 FFFFFFFF 03000000 00000000")) { Posil.PICC_DETECT } as Posil.Message.Reply
        assertEquals(0xF319, noCard.body.code)
        assertNull(noCard.body.data)
        assertFalse(PosilClient.Reply(noCard.error, noCard.body).ok)
    }

    @Test
    fun truncatedPayloadsDoNotThrowPastTheHeader() {
        val short = Posil.decode(hex("00000000 0E010000 00000000 02000000")) { Posil.PICC_DETECT } as Posil.Message.Reply
        assertFalse(short.body.general)
    }

    @Test
    fun pinAndPowerOffAreNeverSent() {
        assertNotNull(Posil.refusal(63, ByteArray(0)))   // PED
        assertNotNull(Posil.refusal(130, ByteArray(0)))  // PED
        // 69 (M1_KEY_AUTH) is now on the list: it opens a sector to read it, and its write
        // siblings stay off. The LowLevelRefusalTest below covers that boundary.
        assertNull(Posil.refusal(69, ByteArray(0)))
        assertNotNull(Posil.refusal(71, ByteArray(0)))   // M1_BLOCK_WRITE
        assertNotNull(Posil.refusal(Posil.SP_POWER, ParcelOut().ints(0).toByteArray()))
        assertNotNull(Posil.refusal(Posil.SP_POWER, ByteArray(0)))
        assertNull(Posil.refusal(Posil.SP_POWER, ParcelOut().ints(1).toByteArray()))
        assertNull(Posil.refusal(Posil.PRINTER_CHECK, ParcelOut().bytes(null).toByteArray()))
    }
}

class PrinterTest {
    @Test
    fun rasterIsPackedLeftToRightAndCentred() {
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        val full = Printer.pack(IntArray(384) { if (it == 0 || it == 383) black else white }, 384, 1)
        assertEquals(0x80.toByte(), full[0])
        assertEquals(0x01.toByte(), full[47])
        val narrow = Printer.pack(intArrayOf(black, black), 2, 1)
        assertEquals(0x01.toByte(), narrow[23]) // dots 191 and 192
        assertEquals(0x80.toByte(), narrow[24])
        // Transparent and light pixels stay white.
        assertTrue(Printer.pack(intArrayOf(0x00000000, 0xFFCCCCCC.toInt()), 2, 1).all { it == 0.toByte() })
    }

    /** The guide's first live receipt: 150 lines make 7 chunks of 20, one of 10 and a 96-dot feed. */
    @Test
    fun chunkingMatchesTheVerifiedReceipt() {
        val job = Printer.chunks(ByteArray(150 * 48))
        assertEquals(9, job.size)
        assertTrue(job.take(7).all { it.size == 961 && it[0] == 0x94.toByte() })
        assertEquals(481, job[7].size)
        assertEquals(0x8A.toByte(), job[7][0])
        assertArrayEquals(byteArrayOf(0x60), job[8])
    }

    @Test
    fun statusIsDecoded() {
        val status = Printer.decodeStatus(FakeDaemon.status(paper = 1, temperature = 31))!!
        assertEquals(384, status.width)
        assertEquals("H_H_PRT48GE", status.name)
        assertEquals(31, status.temperature)
        assertEquals(true, status.paper)
        assertNull(Printer.decodeStatus(ByteArray(2)))
    }

    @Test
    fun aJobRunsTheVerifiedSequence() {
        val daemon = FakeDaemon()
        daemon.client().use { client ->
            client.start()
            Printer.print(client, ByteArray(45 * 48) { 0x55 })
        }
        val prints = daemon.received.filter { it.first == Posil.PRINTER_PRINT }
        assertEquals(listOf(Posil.SCREEN_STATE, Posil.SCREEN_STATE, Posil.PRINTER_CHECK,
            Posil.PRINTER_SET_PARAM, Posil.PRINTER_SET_PARAM, Posil.PRINTER_SET_PARAM), daemon.commands().take(6))
        assertEquals(4, prints.size) // 20 + 20 + 5 lines, then the feed
        prints.forEachIndexed { index, (_, args) ->
            val parcel = ParcelIn(args)
            assertEquals(4, parcel.int())
            assertEquals(index, parcel.int())
        }
        assertEquals(1 + 5 * 48, ParcelIn(prints[2].second).let { it.int(); it.int(); it.bytes()!!.size })
    }

    @Test
    fun noPaperStopsBeforeAnythingIsPrinted() {
        val daemon = FakeDaemon(printerStatus = FakeDaemon.status(paper = 0, temperature = 31))
        daemon.client().use { client ->
            client.start()
            expect(Printer.Problem.NO_PAPER) { Printer.print(client, ByteArray(48)) }
        }
        assertFalse(Posil.PRINTER_PRINT in daemon.commands())
    }

    @Test
    fun aHotHeadStopsBeforeAnythingIsPrinted() {
        val daemon = FakeDaemon(printerStatus = FakeDaemon.status(paper = 1, temperature = 70))
        daemon.client().use { client ->
            client.start()
            expect(Printer.Problem.TOO_HOT) { Printer.print(client, ByteArray(48)) }
        }
        assertFalse(Posil.PRINTER_PRINT in daemon.commands())
    }

    @Test
    fun paperRunningOutMidJobAbortsIt() {
        val daemon = FakeDaemon(printCodes = mapOf(1 to Printer.CODE_NO_PAPER))
        daemon.client().use { client ->
            client.start()
            expect(Printer.Problem.NO_PAPER) { Printer.print(client, ByteArray(200 * 48)) }
        }
        assertTrue(daemon.received.count { it.first == Posil.PRINTER_PRINT } < 11)
    }

    private fun expect(problem: Printer.Problem, block: () -> Unit) {
        try {
            block()
            fail("expected $problem")
        } catch (e: Printer.PrintException) {
            assertEquals(problem, e.problem)
        }
    }
}

class FrontPanelTest {
    /** The guide's colour table; little-endian packing is the classic bug on this panel. */
    @Test
    fun framesAreBigEndianRgb565() {
        val pixels = IntArray(FrontPanel.WIDTH * FrontPanel.HEIGHT)
        pixels[0] = 0xFFFF0000.toInt()
        pixels[1] = 0xFF00FF00.toInt()
        pixels[2] = 0xFF0000FF.toInt()
        pixels[3] = 0xFFFFFFFF.toInt()
        pixels[FrontPanel.WIDTH + 5] = 0xFFFF0000.toInt()
        val frame = FrontPanel.pack(pixels)
        assertEquals(130032, frame.size)
        assertArrayEquals(hex("F800 07E0 001F FFFF 0000"), frame.copyOfRange(0, 10))
        assertArrayEquals(hex("F800"), frame.copyOfRange(2 * (172 + 5), 2 * (172 + 5) + 2))
    }
}

class SessionTest {
    @Test
    fun aClientTheRelayDropsIsReportedAsRejected() {
        FakeDaemon(greet = false).client().use { client ->
            try {
                client.start()
                fail("expected a rejection")
            } catch (e: PosilException) {
                assertEquals(PosilException.Reason.REJECTED, e.reason)
            }
        }
    }

    @Test
    fun aSecureProcessorThatNeverGetsReadyTimesOut() {
        FakeDaemon(spState = 1).client().use { client ->
            try {
                client.start(readyTimeoutMs = 300)
                fail("expected not ready")
            } catch (e: PosilException) {
                assertEquals(PosilException.Reason.NOT_READY, e.reason)
            }
        }
    }

    @Test
    fun aSilentCommandTimesOutAndForbiddenOnesNeverLeave() {
        val daemon = FakeDaemon(silentCommands = setOf(Posil.PRINTER_CHECK))
        daemon.client().use { client ->
            client.start()
            try {
                client.request(Posil.PRINTER_CHECK, ParcelOut().bytes(null).toByteArray(), 200)
                fail("expected a timeout")
            } catch (e: PosilException) {
                assertEquals(PosilException.Reason.TIMEOUT, e.reason)
            }
            try {
                client.request(130)
                fail("expected a refusal")
            } catch (e: PosilException) {
                assertEquals(PosilException.Reason.REFUSED, e.reason)
            }
        }
        assertFalse(130 in daemon.commands())
    }
}

/**
 * The gate on the low-level channels. These ids reach the card below an APDU, so what they may
 * carry is the whole safety argument: reads yes, anything that changes a card no.
 */
class LowLevelRefusalTest {
    private fun raw(frame: ByteArray) = Posil.refusal(Posil.PICC_EXEC_RAW_CMD, ParcelOut().bytes(frame).toByteArray())

    private fun vicc(frame: ByteArray) =
        Posil.refusal(Posil.PICC_EXEC_VICC_CMD, ParcelOut().int(1).bytes(frame).toByteArray())

    @Test
    fun theReadOpcodesOfATypeTwoTagArePermitted() {
        assertNull(raw(hex("3004")))   // READ page 4
        assertNull(raw(hex("60")))     // GET_VERSION
        assertNull(raw(hex("3C00")))   // READ_SIG
        assertNull(raw(hex("3900")))   // READ_CNT
    }

    @Test
    fun everyWriteOpcodeIsRefused() {
        // A2 WRITE and A0 COMPATIBILITY_WRITE change a page; 1B PWD_AUTH burns a try counter.
        for (frame in listOf("A204DEADBEEF", "A004", "1BFFFFFFFF")) {
            val refusal = raw(hex(frame))
            assertNotNull("$frame must be refused", refusal)
            assertTrue(refusal!!, refusal.contains("is not a read"))
        }
    }

    @Test
    fun anUnknownOpcodeIsRefusedRatherThanAssumedHarmless() {
        assertNotNull(raw(hex("7F00")))
        assertNotNull(raw(ByteArray(0)))
    }

    @Test
    fun vicinityReadsPassAndVicinityWritesDoNot() {
        assertNull(vicc(hex("222BE004010203040506")))   // GET_SYSTEM_INFO, addressed
        assertNull(vicc(hex("2220E00401020304050600"))) // READ_SINGLE_BLOCK
        assertNotNull(vicc(hex("2221E00401020304050600DEADBEEF"))) // WRITE_SINGLE_BLOCK
        assertNotNull(vicc(hex("2227E004010203040506"))) // LOCK_AFI
    }

    @Test
    fun theWriteRequestIdsAreNotOnTheAllowList() {
        // M1_BLOCK_WRITE, M1_BLOCK_OPERATE, NFCTAG_UPDATE, EMULATION_WRITE_DATA.
        for (cmd in listOf(71, 72, 203, 65530)) {
            assertNotNull("request $cmd must stay off the allow-list", Posil.refusal(cmd, ByteArray(0)))
        }
    }
}
