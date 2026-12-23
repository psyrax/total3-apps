package cc.iwakura.total3.posil

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private fun hex(text: String) = text.filter { !it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/** The layout of the guide's live example (PICC.md §4) with made-up values: 43 bytes. */
private val TYPE_A = hex("41 00 07 04112233445566 200000 4102 4403 4202 0020 4314") + ByteArray(20) { (0x70 + it).toByte() }

private fun started(daemon: FakeDaemon) = daemon.client().also { it.start() }

class PiccTest {
    @Test
    fun detectDataParses() {
        val target = Picc.parseDetect(TYPE_A)!!
        assertEquals(43, TYPE_A.size)
        assertEquals('A'.code, target.type)
        assertEquals(0, target.channel)
        assertArrayEquals(hex("04112233445566"), target.uid)
        assertArrayEquals(hex("4403"), target.atqa)
        assertEquals(0x20, target.sak)
        assertEquals(20, target.ats!!.size)
    }

    @Test
    fun shortOrCutDetectDataDoesNotThrow() {
        assertNull(Picc.parseDetect(ByteArray(0)))
        assertNull(Picc.parseDetect(hex("41 00 07 0411")))
        assertNull(Picc.parseDetect(hex("41 00 0B 0102030405060708090A0B")))
        // The identifier alone is enough; a TLV that runs past the end is dropped.
        val bare = Picc.parseDetect(hex("42 01 04 A1B2C3D4"))!!
        assertEquals(1, bare.channel)
        assertNull(bare.sak)
        val cut = Picc.parseDetect(hex("41 00 04 A1B2C3D4 000000 4102 4403 4305 0102"))!!
        assertArrayEquals(hex("4403"), cut.atqa)
        assertNull(cut.ats)
    }

    @Test
    fun readFollowsTheVerifiedSequenceAndClosesTheReader() {
        val select = hex("00A404000E325041592E5359532E444446303100")
        val daemon = FakeDaemon(
            detects = listOf(Picc.CODE_NO_CARD to null, Picc.CODE_NO_CARD to null, 0 to TYPE_A),
            card = { if (it.contentEquals(select)) hex("6F00 9000") else hex("6A82") },
        )
        started(daemon).use { client ->
            val answers = Picc.read(client, pollMs = 5) { target, channel, _ ->
                assertEquals(7, target.uid.size)
                listOf(channel.exchange(select), channel.exchange(hex("00B2010C00")))
            }
            assertArrayEquals(hex("6F009000"), answers[0])
            assertArrayEquals(hex("6A82"), answers[1])
        }
        val reader = daemon.commands().filter { it != Posil.SCREEN_STATE }
        assertEquals(listOf(
            Posil.PICC_CLOSE, Posil.PICC_OPEN, Posil.PICC_DETECT, Posil.PICC_DETECT, Posil.PICC_DETECT,
            Posil.PICC_APDU, Posil.PICC_APDU, Posil.PICC_REMOVE, Posil.PICC_CLOSE,
        ), reader)
        val remove = daemon.received.first { it.first == Posil.PICC_REMOVE }.second
        assertArrayEquals(ParcelOut().ints('R'.code, 0).toByteArray(), remove)
    }

    @Test
    fun readerIsClosedWhenTheBlockThrows() {
        val daemon = FakeDaemon(detects = listOf(0 to TYPE_A))
        started(daemon).use { client ->
            try {
                Picc.read<Unit>(client, pollMs = 5) { _, _, _ -> throw IllegalStateException("decoder failed") }
                fail("expected the block's exception")
            } catch (e: IllegalStateException) {
                assertEquals("decoder failed", e.message)
            }
        }
        assertEquals(listOf(Posil.PICC_REMOVE, Posil.PICC_CLOSE), daemon.commands().takeLast(2))
    }

    private fun problemOf(daemon: FakeDaemon, waitMs: Long = 40, cancelled: () -> Boolean = { false }): ReaderException.Problem {
        started(daemon).use { client ->
            try {
                Picc.read(client, waitMs = waitMs, pollMs = 5, cancelled = cancelled) { _, _, _ -> }
                fail("expected a ReaderException")
            } catch (e: ReaderException) {
                return e.problem
            }
        }
        throw AssertionError()
    }

    @Test
    fun noCardEndsTheWaitAndClosesTheReader() {
        val daemon = FakeDaemon()
        assertEquals(ReaderException.Problem.NO_CARD, problemOf(daemon))
        assertEquals(Posil.PICC_CLOSE, daemon.commands().last())
        assertTrue(Posil.PICC_REMOVE !in daemon.commands())
    }

    @Test
    fun severalCardsAndCancellationAreReported() {
        assertEquals(ReaderException.Problem.SEVERAL_CARDS, problemOf(FakeDaemon(detects = listOf(Picc.CODE_SEVERAL_CARDS to null))))
        val cancelling = FakeDaemon()
        assertEquals(ReaderException.Problem.CANCELLED, problemOf(cancelling, waitMs = 10_000, cancelled = { true }))
        assertEquals(Posil.PICC_CLOSE, cancelling.commands().last())
        assertEquals(ReaderException.Problem.UNREADABLE, problemOf(FakeDaemon(detects = listOf(0 to hex("4100")))))
    }

    @Test
    fun aReaderThatDoesNotOpenIsNotPolled() {
        val daemon = FakeDaemon(piccOpenCode = 0xF301)
        assertEquals(ReaderException.Problem.OPEN_FAILED, problemOf(daemon))
        assertTrue(Posil.PICC_DETECT !in daemon.commands())
    }

    @Test
    fun aSilentCardIsNullAndPinCommandsNeverLeave() {
        val daemon = FakeDaemon(detects = listOf(0 to TYPE_A))
        started(daemon).use { client ->
            Picc.read(client, pollMs = 5) { _, channel, _ ->
                assertNull(channel.exchange(hex("00B2010C00")))
                for (refused in listOf("0020008008241234FFFFFFFFFF", "80AE8000021234", "0088000004AABBCCDD", "00240000", "002C0000")) {
                    try {
                        channel.exchange(hex(refused))
                        fail("$refused should be refused")
                    } catch (e: PosilException) {
                        assertEquals(PosilException.Reason.REFUSED, e.reason)
                    }
                }
            }
        }
        assertEquals(1, daemon.commands().count { it == Posil.PICC_APDU })
        assertNotNull(Apdu.refusal(hex("0020")))
        assertNull(Apdu.refusal(hex("00A4040000")))

        // chip + NIP: VERIFY plaintext offline PIN only with the explicit opt-in
        val verify = Apdu.verifyPlain(Apdu.pinBlockFormat2("1234".toCharArray()))
        assertArrayEquals(hex("0020008008 241234FFFFFFFFFF"), verify)
        assertNotNull(Apdu.refusal(verify))
        assertNull(Apdu.refusal(verify, allowPinVerify = true))
        assertNotNull(Apdu.refusal(hex("0024008008 241234FFFFFFFFFF"), allowPinVerify = true)) // CHANGE never
        assertNotNull(Apdu.refusal(hex("0020008108 241234FFFFFFFFFF"), allowPinVerify = true)) // P2 != 0x80
        assertNotNull(Apdu.refusal(hex("0020008004 241234FF"), allowPinVerify = true))         // wrong Lc
        assertArrayEquals(hex("25 12 34 5F FF FF FF FF"), Apdu.pinBlockFormat2("12345".toCharArray()))
    }
}

class IccTest {
    @Test
    fun anEmptySlotReturnsNullAndPowersDown() {
        val daemon = FakeDaemon(chipPresent = false)
        started(daemon).use { client -> assertNull(Icc.readIfPresent(client) { _, _ -> "read" }) }
        assertEquals(listOf(Posil.ICC_SELECT_SLOT, Posil.ICC_DETECT, Posil.ICC_CLOSE),
            daemon.commands().filter { it != Posil.SCREEN_STATE })
        assertArrayEquals(hex("01000000 00000000"), daemon.received.first { it.first == Posil.ICC_SELECT_SLOT }.second)
    }

    @Test
    fun aPresentCardIsPoweredReadAndClosed() {
        val daemon = FakeDaemon(chipPresent = true, card = { hex("6A82") })
        started(daemon).use { client ->
            val result = Icc.readIfPresent(client) { atr, channel ->
                assertArrayEquals(hex("3B680000"), atr)
                channel.exchange(hex("00A404000E315041592E5359532E444446303100"))!!
            }
            assertArrayEquals(hex("6A82"), result)
        }
        assertEquals(listOf(Posil.ICC_SELECT_SLOT, Posil.ICC_DETECT, Posil.ICC_OPEN, Posil.ICC_APDU, Posil.ICC_CLOSE),
            daemon.commands().filter { it != Posil.SCREEN_STATE })
    }

    @Test
    fun aCardThatDoesNotResetFailsAndIsPoweredDown() {
        val daemon = FakeDaemon(chipPresent = true, atr = null)
        started(daemon).use { client ->
            try {
                Icc.readIfPresent(client) { _, _ -> "read" }
                fail("expected OPEN_FAILED")
            } catch (e: ReaderException) {
                assertEquals(ReaderException.Problem.OPEN_FAILED, e.problem)
            }
        }
        assertEquals(Posil.ICC_CLOSE, daemon.commands().last())
    }
}
