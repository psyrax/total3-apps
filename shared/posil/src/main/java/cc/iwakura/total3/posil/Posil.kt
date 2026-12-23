package cc.iwakura.total3.posil

import java.io.IOException

/**
 * POSIL message ids and the wire codec, written from the firmware project's developer guide
 * (total3-backup-kit docs/dev/TRANSPORT.md). PED, PIN and key ids are deliberately absent.
 */
object Posil {
    const val GET_SP_STATUS = 1
    const val SP_POWER = 2
    const val SCREEN_STATE = 4
    const val SYS_GET_VERSION = 16
    const val MAGCARD_OPEN = 33
    const val MAGCARD_CLOSE = 34
    const val MAGCARD_GET_DATA = 35
    const val PRINTER_CHECK = 48
    const val PRINTER_SET_PARAM = 49
    const val PRINTER_PRINT = 50
    const val PRINTER_CTRL_FEED = 51
    const val PICC_OPEN = 64
    const val PICC_DETECT = 65
    const val PICC_APDU = 66
    const val PICC_REMOVE = 67
    const val PICC_CLOSE = 68

    // Below an APDU. These are reads: the reader authenticates a MIFARE sector, reads a block,
    // or puts one ISO 14443-3 / ISO 15693 frame on the air. The write siblings
    // (M1_BLOCK_WRITE = 71, M1_BLOCK_OPERATE = 72, NFCTAG_UPDATE = 203,
    // EMULATION_WRITE_DATA = 65530) are deliberately absent and must stay absent: this app
    // reads cards, it does not modify them.
    const val PICC_M1_KEY_AUTH = 69
    const val PICC_M1_BLOCK_READ = 70
    const val PICC_EXEC_RAW_CMD = 73
    const val PICC_EXEC_VICC_CMD = 74
    const val ICC_DETECT = 96
    const val ICC_OPEN = 97
    const val ICC_APDU = 98
    const val ICC_CLOSE = 99
    const val ICC_SELECT_SLOT = 100

    const val EVENT_CONNECTED = 4096
    const val EVENT_SP_STATE = 4097
    const val EVENT_FAILED_IN_PIN = 4099
    /** A swipe, or an echo after MAGCARD_OPEN. Its data is cardholder data: see [Msr]. */
    const val EVENT_SWIPE = 4129
    const val EVENT_PRINT_RESULT = 4146

    const val SP_OFF = 0
    const val SP_READY = 3

    const val ERROR_SP_NOT_AVAILABLE = 1
    const val ERROR_GENERIC = 2
    const val ERROR_NOT_SUPPORTED = 3

    const val MAX_FRAME = 8192

    /** What a client built on this module may send. Extend deliberately; never add PED ids. */
    private val ALLOWED = setOf(
        GET_SP_STATUS, SP_POWER, SCREEN_STATE, SYS_GET_VERSION,
        MAGCARD_OPEN, MAGCARD_CLOSE, MAGCARD_GET_DATA,
        PRINTER_CHECK, PRINTER_SET_PARAM, PRINTER_PRINT, PRINTER_CTRL_FEED,
        PICC_OPEN, PICC_DETECT, PICC_APDU, PICC_REMOVE, PICC_CLOSE,
        PICC_M1_KEY_AUTH, PICC_M1_BLOCK_READ, PICC_EXEC_RAW_CMD, PICC_EXEC_VICC_CMD,
        ICC_DETECT, ICC_OPEN, ICC_APDU, ICC_CLOSE, ICC_SELECT_SLOT,
    )

    /** `null` when the request may be sent, else why it is refused. */
    fun refusal(cmd: Int, args: ByteArray): String? {
        if (cmd !in ALLOWED) return "command $cmd is not on the allow-list"
        // A raw frame is the one command on the list whose meaning is not fixed by its id: the
        // opcode travels inside. Allowing it would otherwise open writing through the back door,
        // so the frame is read and only the read opcodes of each family are let through.
        if (cmd == PICC_EXEC_RAW_CMD || cmd == PICC_EXEC_VICC_CMD) {
            val frame = runCatching { ParcelIn(args).let { if (cmd == PICC_EXEC_VICC_CMD) it.int(); it.bytes() } }
                .getOrNull() ?: return "malformed raw frame"
            val refusal = rawRefusal(cmd, frame)
            if (refusal != null) return refusal
        }
        if (cmd == SP_POWER) {
            val on = runCatching { ParcelIn(args).let { if (it.int() == 1) it.int() else 0 } }.getOrDefault(0)
            // SP_POWER(0) marks the secure processor off in the daemon; nothing here may send it.
            if (args.size != 8 || on == 0) return "SP_POWER off (or malformed) is never sent"
        }
        return null
    }

    /** ISO 14443-3 read opcodes: READ, GET_VERSION, READ_SIG, READ_CNT, and the FAST_READ. */
    private val RAW_READS = setOf(0x30, 0x60, 0x3C, 0x39, 0x3A)

    /** ISO 15693 read opcodes: inventory, stay quiet, read single/multiple, system info. */
    private val VICC_READS = setOf(0x01, 0x02, 0x20, 0x23, 0x2B, 0x2C)

    /**
     * `null` when a raw frame only reads. Named opcodes rather than a blocklist: an opcode that
     * is not recognised is refused, so a new write command cannot slip through by being unknown.
     */
    fun rawRefusal(cmd: Int, frame: ByteArray): String? {
        if (frame.isEmpty()) return "an empty raw frame is never sent"
        return if (cmd == PICC_EXEC_VICC_CMD) {
            // [flags, opcode, ...]; the opcode is the second byte.
            val opcode = frame.getOrNull(1)?.toInt()?.and(0xFF) ?: return "vicinity frame without an opcode"
            if (opcode in VICC_READS) null else "ISO 15693 opcode %02X is not a read".format(opcode)
        } else {
            val opcode = frame[0].toInt() and 0xFF
            if (opcode in RAW_READS) null else "ISO 14443-3 opcode %02X is not a read".format(opcode)
        }
    }

    private val VOID_REPLIES = setOf(2, 3, 4, 5, 6, 33, 50)

    /** `[BE32 length][cmd][serial][args]`, ready for one write. */
    fun frame(cmd: Int, serial: Int, args: ByteArray = ByteArray(0)): ByteArray {
        val payload = ParcelOut().int(cmd and 0x0FFFFFFF).int(serial).toByteArray() + args
        require(payload.size in 8..MAX_FRAME) { "payload of ${payload.size} bytes is outside 8..$MAX_FRAME" }
        val n = payload.size
        return byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + payload
    }

    /** A decoded reply or event body. `code` is the secure processor's status word (0 = success). */
    data class Body(
        val general: Boolean = false,
        val code: Int = -1,
        val data: ByteArray? = null,
        val ints: IntArray? = null,
        val state: Int = -1,
        /** The secure processor command a general body refers to (used by event 4099). */
        val spCommand: Int = -1,
    )

    sealed class Message {
        data class Reply(val serial: Int, val error: Int, val body: Body) : Message()
        data class Event(val id: Int, val body: Body) : Message()
    }

    /**
     * Decodes one frame payload. [commandOf] maps a reply's serial to the command that used it
     * (or `null` when it is no longer tracked). Short or extra bytes never throw past the header.
     */
    fun decode(payload: ByteArray, commandOf: (Int) -> Int?): Message {
        val input = ParcelIn(payload)
        return when (val type = input.int()) {
            0 -> {
                val serial = input.int()
                val error = input.int()
                val cmd = commandOf(serial)
                val body = when {
                    cmd == null -> if (input.available >= 24) general(input) else Body()
                    cmd in VOID_REPLIES -> Body() // the live daemon appends 20 bytes here: ignored
                    cmd == GET_SP_STATUS -> runCatching { Body(ints = ints(input)) }.getOrDefault(Body())
                    else -> general(input)
                }
                Message.Reply(serial, error, body)
            }
            1 -> {
                val id = input.int() and 0x0FFFFFFF
                val body = runCatching {
                    when (id) {
                        EVENT_CONNECTED -> Body(ints = ints(input))
                        EVENT_SP_STATE -> Body(state = input.int())
                        else -> general(input)
                    }
                }.getOrDefault(Body())
                Message.Event(id, body)
            }
            else -> throw IOException("unknown POSIL message type $type")
        }
    }

    private fun ints(input: ParcelIn): IntArray {
        val count = input.int()
        if (count < 0 || count > 1024 || count * 4 > input.available) throw IOException("bad ints count $count")
        return IntArray(count) { input.int() }
    }

    /** GeneralRsp: startTag, packLen, packNo, cmd, code, data, then a trailer that may be missing. */
    private fun general(input: ParcelIn): Body {
        if (input.available < 24) return Body()
        return try {
            input.int(); input.int(); input.int()
            val spCommand = input.int()
            val code = input.int()
            Body(general = true, code = code, data = input.bytes(), spCommand = spCommand)
        } catch (_: IOException) {
            Body()
        }
    }
}
