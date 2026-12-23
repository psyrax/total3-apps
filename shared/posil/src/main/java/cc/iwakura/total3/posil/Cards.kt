package cc.iwakura.total3.posil

import java.io.IOException

/** Why a card read did not start. */
class ReaderException(val problem: Problem, message: String) : IOException(message) {
    enum class Problem {
        /** Nothing was presented before the wait ran out. */
        NO_CARD,
        /** More than one contactless card is in the field. */
        SEVERAL_CARDS,
        /** The reader refused to open or to power the card. */
        OPEN_FAILED,
        /** The reader reported a card in a layout this module cannot parse. */
        UNREADABLE,
        /** The caller cancelled the wait. */
        CANCELLED,
    }
}

/** Exchanges one command APDU. Returns the answer with its status word, or `null` when the card is silent. */
fun interface ApduChannel {
    fun exchange(command: ByteArray): ByteArray?
}

/**
 * The reader below an APDU: MIFARE Classic authentication and block reads, ISO 14443-3 raw
 * frames and ISO 15693 commands. [channel] names the family; the ids match `lowlevel::channel`
 * in the Rust core, which is the only caller.
 *
 * Reads only. [Posil.refusal] rejects the write ids outright and inspects every raw frame, so a
 * caller cannot reach a write through this interface.
 */
fun interface LowChannel {
    fun low(channel: Int, payload: ByteArray): ByteArray?
}

/** The gate every command APDU passes before it reaches a card. */
object Apdu {
    /**
     * `null` when the APDU may be sent, else why it is refused. Refused by instruction byte,
     * whatever the class: PIN handling (VERIFY, CHANGE and RESET of reference data) and the
     * commands that take part in a payment (INTERNAL AUTHENTICATE, GENERATE AC). Extend
     * deliberately; nothing here may ever send a PIN to a card.
     *
     * [allowPinVerify] is the single, narrow exception for the app's "chip + NIP" flow: a VERIFY
     * of an offline plaintext PIN (`00 20 00 80 08 <8-byte block>`). CHANGE/RESET, any other
     * P1/P2 and enciphered PIN formats stay refused, and the default is still refusal.
     */
    fun refusal(command: ByteArray, allowPinVerify: Boolean = false): String? {
        if (command.size < 4) return "APDU shorter than a header"
        val ins = command[1].toInt() and 0xff
        if (allowPinVerify && ins == 0x20) {
            val plainOffline = (command[0].toInt() and 0xff) == 0x00 &&
                (command[2].toInt() and 0xff) == 0x00 &&
                (command[3].toInt() and 0xff) == 0x80 &&
                command.size == 13 && (command[4].toInt() and 0xff) == 0x08
            return if (plainOffline) null
            else "only plaintext offline PIN VERIFY (00 20 00 80 08 <block>) is allowed"
        }
        return when (ins) {
            0x20, 0x24, 0x2C -> "PIN commands are never sent to a card"
            0x88, 0xAE -> "authentication and cryptogram commands are not sent"
            else -> null
        }
    }

    internal fun channel(client: PosilClient, cmd: Int, allowPinVerify: Boolean = false) = ApduChannel { command ->
        refusal(command, allowPinVerify)?.let { throw PosilException(PosilException.Reason.REFUSED, it) }
        val reply = client.request(cmd, ParcelOut().bytes(command).toByteArray(), 5_000)
        reply.body.data?.takeIf { reply.ok && it.size >= 2 }
    }

    /**
     * ISO 9564-1 format 2 block for an offline plaintext PIN: nibble `2` + digit count, the digits
     * packed in BCD, `F` filler to 8 bytes (4-digit 1234 -> `24 12 34 FF FF FF FF FF`).
     */
    fun pinBlockFormat2(pin: CharArray): ByteArray {
        require(pin.size in 4..12) { "PIN length must be 4..12 digits" }
        require(pin.all { it in '0'..'9' }) { "PIN must be digits only" }
        val block = ByteArray(8) { 0xFF.toByte() }
        block[0] = ((0x20 or pin.size) and 0xFF).toByte()
        var i = 0
        while (i < pin.size) {
            val hi = pin[i] - '0'
            val lo = if (i + 1 < pin.size) pin[i + 1] - '0' else 0x0F
            block[1 + i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return block
    }

    /** VERIFY for an offline plaintext PIN (P2 = 0x80). Pairs with [pinBlockFormat2]. */
    fun verifyPlain(pinBlock: ByteArray): ByteArray {
        require(pinBlock.size == 8) { "PIN block must be 8 bytes" }
        return byteArrayOf(0x00, 0x20, 0x00, 0x80.toByte(), 0x08) + pinBlock
    }
}

/** The contactless reader (ISO 14443 A/B, APDU level). Sequences from the firmware guide, PICC.md §3. */
object Picc {
    const val CODE_NO_CARD = 0xF319
    const val CODE_SEVERAL_CARDS = 0xF37C

    /**
     * Detects to cycle through, one per poll: ISO 14443 A/B (0), MIFARE 'M' (77) and 'X' (88).
     * The ISO detect never selects a MIFARE Classic; those only answer the last two, and a
     * card that speaks ISO-DEP keeps answering mode 0.
     */
    val DETECT_MODES = intArrayOf(0, 77, 88)

    /** posrelay resets the touch/NFC coexistence node shortly after a close; the next open waits for it. */
    const val SETTLE_MS = 200L
    private const val REMOVE = 'R'.code

    /** What the reader reports about the card it selected. */
    class Target(
        /** `'A'` (0x41), `'B'` (0x42) or `'M'` (0x4D, MIFARE Classic as the reader names it). */
        val type: Int,
        /** Logical channel, needed to release the card. */
        val channel: Int,
        val uid: ByteArray,
        val atqa: ByteArray?,
        val sak: Int?,
        val ats: ByteArray?,
    )

    /**
     * `[type][channel][uid length][uid][3 bytes][TLVs: 0x41 ATQA, 0x42 .. SAK, 0x43 ATS]`.
     * Returns `null` when even the identifier is not there; unknown or cut TLVs are skipped.
     */
    fun parseDetect(data: ByteArray): Target? {
        if (data.size < 3) return null
        val length = data[2].toInt() and 0xff
        if (length !in 1..10 || data.size < 3 + length) return null
        var atqa: ByteArray? = null
        var sak: Int? = null
        var ats: ByteArray? = null
        var at = 3 + length + 3
        while (at + 2 <= data.size) {
            val tag = data[at].toInt() and 0xff
            val size = data[at + 1].toInt() and 0xff
            if (at + 2 + size > data.size) break
            val value = data.copyOfRange(at + 2, at + 2 + size)
            when (tag) {
                0x41 -> atqa = value
                0x42 -> sak = value.lastOrNull()?.let { it.toInt() and 0xff }
                0x43 -> ats = value
            }
            at += 2 + size
        }
        return Target(data[0].toInt() and 0xff, data[1].toInt() and 0xff, data.copyOfRange(3, 3 + length), atqa, sak, ats)
    }

    /**
     * Opens the reader, waits up to [waitMs] for one card and runs [block] with it. The card is
     * released and the reader closed whatever happens. Blocking; never call it on the main thread.
     *
     * @throws ReaderException when no single card could be selected
     */
    fun <T> read(
        client: PosilClient,
        waitMs: Long = 30_000,
        pollMs: Long = 500,
        cancelled: () -> Boolean = { false },
        block: (Target, ApduChannel, LowChannel) -> T,
    ): T = client.session {
        // A reader left open by a previous client would make OPEN fail; any result is fine here.
        try {
            client.request(Posil.PICC_CLOSE, timeoutMs = 3_000)
        } catch (e: PosilException) {
            if (e.reason != PosilException.Reason.TIMEOUT) throw e
        }
        pause(SETTLE_MS)
        val opened = client.request(Posil.PICC_OPEN)
        if (!opened.ok) {
            throw ReaderException(ReaderException.Problem.OPEN_FAILED, "PICC_OPEN error ${opened.error} code ${opened.body.code}")
        }
        var target: Target? = null
        try {
            val deadline = System.nanoTime() + waitMs * 1_000_000
            var mode = 0
            while (target == null) {
                if (cancelled()) throw ReaderException(ReaderException.Problem.CANCELLED, "cancelled")
                val reply = client.request(Posil.PICC_DETECT, ParcelOut().ints(DETECT_MODES[mode]).toByteArray())
                mode = (mode + 1) % DETECT_MODES.size
                val data = reply.body.data
                when {
                    reply.ok && data != null -> target = parseDetect(data)
                        ?: throw ReaderException(ReaderException.Problem.UNREADABLE, "card info of ${data.size} bytes")
                    reply.body.code == CODE_SEVERAL_CARDS ->
                        throw ReaderException(ReaderException.Problem.SEVERAL_CARDS, "several cards in the field")
                    System.nanoTime() >= deadline ->
                        throw ReaderException(ReaderException.Problem.NO_CARD, "no card in $waitMs ms")
                    else -> pause(pollMs)
                }
            }
            block(target, Apdu.channel(client, Posil.PICC_APDU), lowChannel(client))
        } finally {
            // Cleanup must not hide the result or the original failure.
            target?.let {
                runCatching { client.request(Posil.PICC_REMOVE, ParcelOut().ints(REMOVE, it.channel).toByteArray(), 3_000) }
            }
            runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
        }
    }

    /** Channel ids, mirrored by `lowlevel::channel` in the Rust core. */
    const val LOW_RAW = 1
    const val LOW_CLASSIC_AUTH = 2
    const val LOW_CLASSIC_READ = 3
    const val LOW_VICC = 4

    /**
     * Maps each low-level channel to its POSIL request, with the argument layout the daemon
     * expects (taken from `POSIL.PiccardM1KeyAuth`, `PiccardM1BlockRead`, `PiccardExecRawCmd`
     * and `PiccardExecViccCmd`).
     *
     * A card that refuses, or a reader that answers an error, becomes `null`: that is a fact
     * about the card, not a failure of the link, and the core needs to tell them apart.
     */
    fun lowChannel(client: PosilClient): LowChannel = LowChannel { channel, payload ->
        val (cmd, args) = when (channel) {
            LOW_RAW -> Posil.PICC_EXEC_RAW_CMD to ParcelOut().bytes(payload).toByteArray()
            LOW_VICC -> Posil.PICC_EXEC_VICC_CMD to ParcelOut().int(1).bytes(payload).toByteArray()
            LOW_CLASSIC_AUTH -> {
                // [key_b, block, key(6), uid(4..10)]. The daemon wants the SDK's key type
                // (65 = A, 66 = B), not the boolean: 0/1 answers 0xF447 (bad argument).
                if (payload.size < 8) return@LowChannel null
                val keyB = payload[0].toInt() != 0
                val block = payload[1].toInt()
                val key = payload.copyOfRange(2, 8)
                val uid = payload.copyOfRange(8, payload.size)
                Posil.PICC_M1_KEY_AUTH to ParcelOut().int(if (keyB) 66 else 65).int(block).bytes(key).bytes(uid).toByteArray()
            }
            LOW_CLASSIC_READ -> {
                if (payload.isEmpty()) return@LowChannel null
                Posil.PICC_M1_BLOCK_READ to ParcelOut().int(1).int(payload[0].toInt() and 0xFF).toByteArray()
            }
            else -> return@LowChannel null
        }
        val reply = runCatching { client.request(cmd, args, timeoutMs = 5_000) }.getOrNull() ?: return@LowChannel null
        when {
            // An authentication has no payload: success is the status word alone.
            reply.ok && reply.body.data == null -> byteArrayOf(0)
            reply.ok -> reply.body.data
            else -> null
        }
    }

    private fun pause(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ReaderException(ReaderException.Problem.CANCELLED, "interrupted")
        }
    }
}

/** The contact chip reader, customer slot. Sequences from the firmware guide, ICC.md §3. */
object Icc {
    private const val CUSTOMER_SLOT: Byte = 0

    /**
     * If a card is in the chip slot, powers it and runs [block] with its ATR; returns `null`
     * without waiting when the slot is empty. The card is powered down whatever happens.
     *
     * @throws ReaderException when a card is present but does not answer the reset
     */
    fun <T : Any> readIfPresent(
        client: PosilClient,
        allowPinVerify: Boolean = false,
        block: (atr: ByteArray, ApduChannel) -> T,
    ): T? = client.session {
        val selected = client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(CUSTOMER_SLOT)).toByteArray())
        if (!selected.ok) return@session null
        try {
            // Any non-zero code means "no card": the code for an empty slot is not documented.
            if (!client.request(Posil.ICC_DETECT).ok) return@session null
            val opened = client.request(Posil.ICC_OPEN)
            val atr = opened.body.data
            if (!opened.ok || atr == null) {
                throw ReaderException(ReaderException.Problem.OPEN_FAILED, "ICC_OPEN error ${opened.error} code ${opened.body.code}")
            }
            block(atr, Apdu.channel(client, Posil.ICC_APDU, allowPinVerify))
        } finally {
            runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
        }
    }
}
