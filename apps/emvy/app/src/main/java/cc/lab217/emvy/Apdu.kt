package cc.lab217.emvy

/** One command APDU (short length encoding). Ported from EMVy's `emvy/core/apdu.py`. */
class Apdu(
    val cla: Int,
    val ins: Int,
    val p1: Int = 0,
    val p2: Int = 0,
    val data: ByteArray = ByteArray(0),
    val le: Int? = null,
) {
    fun toBytes(): ByteArray {
        val out = java.io.ByteArrayOutputStream(4 + data.size + 2)
        out.write(cla and 0xFF)
        out.write(ins and 0xFF)
        out.write(p1 and 0xFF)
        out.write(p2 and 0xFF)
        if (data.isNotEmpty()) {
            require(data.size <= 255) { "APDU extendida no soportada (Lc > 255)" }
            out.write(data.size and 0xFF)
            out.write(data)
        }
        if (le != null) out.write(le and 0xFF)
        return out.toByteArray()
    }
}

/** Response APDU: data + status word (SW1 SW2). */
class Response(
    val data: ByteArray,
    val sw1: Int,
    val sw2: Int,
) {
    val sw: Int get() = (sw1 and 0xFF) shl 8 or (sw2 and 0xFF)
    val ok: Boolean get() = sw == 0x9000
    val swHex: String get() = "%04X".format(sw)

    fun full(): ByteArray = data + byteArrayOf(sw1.toByte(), sw2.toByte())

    fun swText(): String = ApduCommands.statusWord(sw1 and 0xFF, sw2 and 0xFF)
}

/** One raw command/response pair with its elapsed time since the previous exchange (ms). */
class Exchange(val command: ByteArray, val response: ByteArray, val tMs: Long)

/** Low level: sends command bytes, returns null when the card is silent. */
fun interface RawTransport {
    fun exchange(command: ByteArray): Response?
}

/**
 * High level transceiver: resolves 6Cxx (retry with exact Le) and 61xx (GET RESPONSE chain) the
 * same way EMVy's `make_transceiver` does, and records every raw exchange for the session log.
 */
class Transceiver(
    private val raw: RawTransport,
    val transcript: MutableList<Exchange> = ArrayList(),
) {
    private var lastAt = 0L

    private fun record(cmd: ByteArray, rsp: Response): Response {
        val now = System.nanoTime() / 1_000_000
        val delta = if (lastAt == 0L) 0L else (now - lastAt).coerceAtLeast(0L)
        lastAt = now
        transcript.add(Exchange(cmd, rsp.full(), delta))
        return rsp
    }

    private fun exchange(cmd: ByteArray): Response {
        val r = raw.exchange(cmd) ?: Response(ByteArray(0), 0, 0)
        return record(cmd, r)
    }

    fun send(apdu: ByteArray): Response {
        var bytes = apdu
        var r = exchange(bytes)
        if (r.sw1 == 0x6C && bytes.size >= 4) {
            // Le incorrecto: reintentar con la longitud exacta (sin campo de datos)
            r = exchange(bytes.copyOf(4) + byteArrayOf(r.sw2.toByte()))
        }
        if (r.sw1 != 0x61) return r
        val acc = java.io.ByteArrayOutputStream()
        acc.write(r.data)
        while (r.sw1 == 0x61) {
            r = exchange(ApduCommands.getResponse(r.sw2 and 0xFF).toBytes())
            acc.write(r.data)
        }
        return Response(acc.toByteArray(), r.sw1, r.sw2)
    }

    fun send(apdu: Apdu): Response = send(apdu.toBytes())
}

/** APDU builders and status word texts, ported from `emvy/core/apdu.py`. */
object ApduCommands {
    const val CLA_ISO = 0x00
    const val CLA_PROP = 0x80
    const val INS_SELECT = 0xA4
    const val INS_READ_RECORD = 0xB2
    const val INS_GET_RESPONSE = 0xC0
    const val INS_GET_DATA = 0xCA
    const val INS_GET_PROCESSING_OPTIONS = 0xA8
    const val INS_GET_CHALLENGE = 0x84
    const val INS_INTERNAL_AUTHENTICATE = 0x88
    const val INS_VERIFY = 0x20
    const val INS_GENERATE_AC = 0xAE
    const val INS_READ_BINARY = 0xB0

    fun select(name: ByteArray, byName: Boolean = true): Apdu =
        Apdu(CLA_ISO, INS_SELECT, if (byName) 0x04 else 0x00, 0x00, name, le = 0x00)

    fun selectHex(aidHex: String): Apdu = select(Hex.bytes(aidHex))

    fun readRecord(record: Int, sfi: Int): Apdu =
        Apdu(CLA_ISO, INS_READ_RECORD, record, ((sfi shl 3) or 0x04) and 0xFF, le = 0x00)

    fun getResponse(length: Int): Apdu = Apdu(CLA_ISO, INS_GET_RESPONSE, 0, 0, le = length and 0xFF)

    fun getData(tag: Int): Apdu =
        Apdu(CLA_PROP, INS_GET_DATA, (tag shr 8) and 0xFF, tag and 0xFF, le = 0x00)

    fun getProcessingOptions(pdolData: ByteArray = ByteArray(0)): Apdu {
        val payload = byteArrayOf(0x83.toByte(), pdolData.size.toByte()) + pdolData
        return Apdu(CLA_PROP, INS_GET_PROCESSING_OPTIONS, 0, 0, payload, le = 0x00)
    }

    fun getChallenge(length: Int = 8): Apdu = Apdu(CLA_ISO, INS_GET_CHALLENGE, 0, 0, le = length)

    fun verifyPlain(pinBlock: ByteArray): Apdu {
        require(pinBlock.size == 8) { "PIN block must be 8 bytes" }
        return Apdu(CLA_ISO, INS_VERIFY, 0x00, 0x80, pinBlock)
    }

    private val SW = mapOf(
        0x9000 to "OK",
        0x6200 to "Advertencia: sin cambios en memoria",
        0x6281 to "Parte de datos corrupta",
        0x6282 to "Fin de archivo/registro antes de leer Le bytes",
        0x6283 to "Archivo seleccionado invalidado",
        0x6284 to "FCI con formato no ISO 7816-4",
        0x6300 to "Advertencia: autenticación fallida",
        0x6400 to "Error de ejecución (estado no cambiado)",
        0x6500 to "Error de memoria (estado cambiado)",
        0x6581 to "Fallo de memoria",
        0x6700 to "Longitud incorrecta (Lc/Le)",
        0x6800 to "Función CLA no soportada",
        0x6881 to "Canal lógico no soportado",
        0x6882 to "Secure messaging no soportado",
        0x6900 to "Comando no permitido",
        0x6981 to "Comando incompatible con el archivo",
        0x6982 to "Estado de seguridad no satisfecho (falta PIN/auth)",
        0x6983 to "Método de autenticación bloqueado (PIN bloqueado)",
        0x6984 to "Dato referenciado invalidado",
        0x6985 to "Condiciones de uso no satisfechas",
        0x6986 to "Comando no permitido (sin EF actual)",
        0x6987 to "Falta dato esperado de secure messaging",
        0x6988 to "Objeto de datos SM incorrecto",
        0x6A00 to "Parámetros P1-P2 incorrectos",
        0x6A80 to "Datos del campo de datos incorrectos",
        0x6A81 to "Función no soportada",
        0x6A82 to "Archivo o aplicación no encontrada",
        0x6A83 to "Registro no encontrado",
        0x6A84 to "Espacio insuficiente en archivo",
        0x6A86 to "P1-P2 incorrectos",
        0x6A88 to "Datos referenciados no encontrados",
        0x6B00 to "P1-P2 incorrectos (offset fuera de EF)",
        0x6D00 to "INS no soportado o inválido",
        0x6E00 to "CLA no soportada",
        0x6F00 to "Sin diagnóstico preciso",
    )

    fun statusWord(sw1: Int, sw2: Int): String {
        val sw = ((sw1 and 0xFF) shl 8) or (sw2 and 0xFF)
        SW[sw]?.let { return it }
        if (sw1 == 0x61) return "Hay $sw2 bytes disponibles (usar GET RESPONSE)"
        if (sw1 == 0x6C) return "Le incorrecto; longitud exacta = $sw2"
        if (sw1 == 0x63 && (sw2 and 0xF0) == 0xC0) return "Verificación fallida, quedan ${sw2 and 0x0F} intentos"
        if (sw1 == 0x64 || sw1 == 0x65) return "Error de ejecución"
        return "Status desconocido %04X".format(sw)
    }
}

/**
 * The card gate, identical to the shared POSIL module's `Apdu.refusal` (the Lab Master agent
 * enforces the same rule): PIN commands and the payment/authentication instructions never reach a
 * payment card, except a plaintext offline PIN VERIFY on the contact chip when explicitly allowed.
 */
object Refusal {
    fun refusal(command: ByteArray, allowPinVerify: Boolean = false): String? {
        if (command.size < 4) return "APDU shorter than a header"
        val ins = command[1].toInt() and 0xFF
        if (allowPinVerify && ins == 0x20) {
            val plainOffline = (command[0].toInt() and 0xFF) == 0x00 &&
                (command[2].toInt() and 0xFF) == 0x00 &&
                (command[3].toInt() and 0xFF) == 0x80 &&
                command.size == 13 && (command[4].toInt() and 0xFF) == 0x08
            return if (plainOffline) null
            else "only plaintext offline PIN VERIFY (00 20 00 80 08 <block>) is allowed"
        }
        return when (ins) {
            0x20, 0x24, 0x2C -> "PIN commands are never sent to a card"
            0x88, 0xAE -> "authentication and cryptogram commands are not sent"
            else -> null
        }
    }

    /** ISO 9564-1 format 2 block for an offline plaintext PIN (1234 -> 24 12 34 FF FF FF FF FF). */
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
}
