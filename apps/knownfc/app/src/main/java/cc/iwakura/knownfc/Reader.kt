package cc.iwakura.knownfc

import android.content.Context
import android.content.pm.PackageManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.nfc.NfcAdapter
import android.util.Log
import cc.iwakura.total3.posil.Apdu
import cc.iwakura.total3.posil.ApduChannel
import cc.iwakura.total3.posil.Icc
import cc.iwakura.total3.posil.Msr
import cc.iwakura.total3.posil.ParcelOut
import cc.iwakura.total3.posil.Picc
import cc.iwakura.total3.posil.Posil
import cc.iwakura.total3.posil.PosilClient
import cc.iwakura.total3.posil.PosilException
import cc.iwakura.total3.posil.Printer
import cc.iwakura.total3.posil.ReaderException
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The device's peripherals as this app reaches them: through the relay socket `posrelay`. */
object Reader {
    private const val RELAY_SOCKET = "posrelay"
    private const val TAG = "knownfc"

    data class Access(val allowed: Boolean, val detail: String)

    private fun connect() = LocalSocket().apply {
        connect(LocalSocketAddress(RELAY_SOCKET, LocalSocketAddress.Namespace.RESERVED))
    }

    /**
     * Closes a relay socket so the relay sees it at once. A plain close does not interrupt the
     * client's reader thread, blocked in a read, and the descriptor then stays open: the relay
     * kept the session and answered "busy" to this app's next connection (measured).
     */
    private fun hangUp(socket: LocalSocket) {
        try { socket.shutdownInput() } catch (_: IOException) {}
        try { socket.shutdownOutput() } catch (_: IOException) {}
        try { socket.close() } catch (_: IOException) {}
    }

    /**
     * Connects, waits until the secure processor is ready, runs [block] and hangs up. The daemon
     * behind the relay resets a connection made while it is still tearing down the previous one
     * (measured: a connect within 100 ms of a close fails with "connection reset"), so a
     * rejection is retried a few times.
     */
    private fun <T> withClient(block: (PosilClient) -> T): T {
        var attempt = 0
        while (true) {
            val socket = try {
                connect()
            } catch (e: IOException) {
                throw PosilException(PosilException.Reason.REJECTED, "no access to the relay socket: ${e.message}")
            }
            val client = PosilClient(socket.inputStream, socket.outputStream)
            try {
                try {
                    // After any session the daemon refuses connections for some seconds and the
                    // relay keeps retrying on its own (measured: up to about 6 s), so wait for it.
                    client.start(greetingTimeoutMs = 20_000)
                } catch (e: PosilException) {
                    if (e.reason != PosilException.Reason.REJECTED || ++attempt >= 4) throw e
                    Thread.sleep(400L * attempt)
                    continue
                }
                return block(client)
            } finally {
                hangUp(socket)
                client.close()
            }
        }
    }

    @Volatile private var access: Access? = null

    /**
     * Whether the relay socket lets this app in, checked once per process by opening the socket
     * and closing it at once. Not repeated: every connection, even an empty one, makes the
     * daemon refuse the next one for some seconds, which made a scan started right after it fail.
     */
    fun relayAccess(): Access = access ?: try {
        hangUp(connect())
        Access(true, "connected")
    } catch (e: Exception) {
        Access(false, e.message ?: e.toString())
    }.also { access = it }

    fun standardNfc(context: Context): String {
        val feature = context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC)
        val adapter = try { NfcAdapter.getDefaultAdapter(context) != null } catch (_: Exception) { false }
        return "feature=$feature adapter=$adapter"
    }

    /** How far a scan has got, for whoever draws it. */
    enum class Stage { WAITING, FOUND, READING }

    /** One APDU request and its answer (may be null if the card was silent), with the gap in ms. */
    class Exchange(val command: ByteArray, val response: ByteArray?, val tMs: Long)

    /** The card as the core's JSON, or a sentence for the user saying why there is none. */
    class Scan(
        val json: String?,
        val problem: String?,
        val viaChip: Boolean = false,
        val swipe: Msr.Summary? = null,
        val transcript: List<Exchange> = emptyList(),
    )

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02X".format(it) }

    private fun problemOf(e: ReaderException): String = when (e.problem) {
        ReaderException.Problem.NO_CARD -> "No se detectó ninguna tarjeta. Acércala a la antena, o inserta el chip, y vuelve a escanear."
        ReaderException.Problem.SEVERAL_CARDS -> "Hay varias tarjetas sobre el lector. Deja solo una y vuelve a escanear."
        ReaderException.Problem.OPEN_FAILED -> "El lector no se pudo encender (${e.message}). Retira la tarjeta, espera unos segundos y reintenta."
        ReaderException.Problem.UNREADABLE -> "El lector detectó una tarjeta que no supo describir (${e.message}). Prueba con una sola tarjeta sobre la antena."
        ReaderException.Problem.CANCELLED -> "Escaneo cancelado."
    }

    private val SEARCH_ALL_LOG = listOf("> ranura de chip", "> antena NFC", "> banda magnética", "> esperando tarjeta…")
    private val SEARCH_BOTH_LOG = listOf("> campo NFC 13.56 MHz", "> lector de banda abierto", "> espera contacto o deslizamiento…")

    /**
     * The single read entry point. Auto-detects the reader: the chip in the contact slot if there
     * is one; otherwise waits up to [waitMs] watching the contactless reader and the magnetic
     * stripe reader at the same time and follows whichever answers first. The capture is saved in
     * [backups] by the core. Blocking: call it off the main thread. [onCommand] receives each
     * command APDU sent (never answers, which may hold cardholder data). [onSearch] tells the
     * screen what is being waited on (title, log lines). [cancelled] ends the wait for a card,
     * not a read under way.
     */
    fun scan(
        backups: File,
        waitMs: Long = 25_000,
        cancelled: () -> Boolean,
        onStage: (Stage) -> Unit,
        onCommand: (ByteArray) -> Unit,
        onSearch: ((String, List<String>) -> Unit)? = null,
        deepDictionary: Boolean = false,
    ): Scan {
        return try {
            withClient { client ->
                val transcript = ArrayList<Exchange>()
                var lastAt = 0L
                fun asked(command: ByteArray, channel: ApduChannel): ByteArray? {
                    onCommand(command)
                    val response = channel.exchange(command)
                    val now = System.nanoTime() / 1_000_000
                    transcript.add(Exchange(command, response, if (lastAt == 0L) 0L else now - lastAt))
                    lastAt = now
                    return response
                }
                onSearch?.invoke("INSERTA O ACERCA LA TARJETA", SEARCH_ALL_LOG)
                onStage(Stage.WAITING)
                // 1) Chip: detected at once when a card is in the contact slot.
                val chip = Icc.readIfPresent(client) { atr, channel ->
                    onStage(Stage.FOUND)
                    onStage(Stage.READING)
                    Core.readContact(
                        atr,
                        object : Core.Transceiver {
                            override fun transceive(command: ByteArray) = asked(command, channel)
                        },
                        backups.absolutePath,
                    )
                }
                if (chip != null) return@withClient Scan(chip, null, viaChip = true, transcript = transcript)
                if (cancelled()) return@withClient Scan(null, "Escaneo cancelado.")

                // 2) Contactless and stripe at the same time: whichever answers first wins.
                onSearch?.invoke("ACERCA O DESLIZA LA TARJETA", SEARCH_BOTH_LOG)
                onStage(Stage.WAITING)
                client.session {
                    val nfcReady = try {
                        // A reader left open by a previous client would make OPEN fail; ignore its result.
                        try {
                            client.request(Posil.PICC_CLOSE, timeoutMs = 3_000)
                        } catch (e: PosilException) {
                            if (e.reason != PosilException.Reason.TIMEOUT) throw e
                        }
                        Thread.sleep(Picc.SETTLE_MS)
                        client.request(Posil.PICC_OPEN).ok
                    } catch (e: Exception) {
                        false
                    }
                    val msrReady = runCatching { client.request(Posil.MAGCARD_OPEN).ok }.getOrDefault(false)
                    Log.i(TAG, "scan wait: nfcReady=$nfcReady msrReady=$msrReady waitMs=$waitMs")
                    if (!nfcReady && !msrReady) {
                        return@session Scan(null, "El lector no se pudo encender. Espera unos segundos y reintenta.")
                    }
                    client.collectSwipes = true
                    var target: Picc.Target? = null
                    var swipe: Msr.Summary? = null
                    try {
                        val deadline = System.nanoTime() + waitMs * 1_000_000
                        var nextDetect = 0L
                        var detectMode = 0
                        var nextSwipePoll = 0L
                        while (target == null && swipe == null) {
                            if (cancelled()) return@session Scan(null, "Escaneo cancelado.")
                            val now = System.nanoTime()
                            if (msrReady && now >= nextSwipePoll) {
                                nextSwipePoll = now + 1_000_000_000L
                                val reply = client.request(Posil.MAGCARD_GET_DATA)
                                val data = reply.body.data?.takeIf { reply.ok }
                                if (data != null) {
                                    if (Msr.hasTrackData(data)) swipe = Msr.summarize(data) else data.fill(0)
                                }
                            }
                            if (swipe == null && msrReady) {
                                // Swipe events (4129) the client collects while collectSwipes is set.
                                val event = client.swipes.poll(60, TimeUnit.MILLISECONDS)
                                if (event != null) {
                                    if (Msr.hasTrackData(event)) swipe = Msr.summarize(event) else event.fill(0)
                                }
                            }
                            if (swipe == null && nfcReady && System.nanoTime() >= nextDetect) {
                                nextDetect = System.nanoTime() + 400_000_000L
                                val reply = client.request(Posil.PICC_DETECT, ParcelOut().ints(Picc.DETECT_MODES[detectMode]).toByteArray())
                                detectMode = (detectMode + 1) % Picc.DETECT_MODES.size
                                val data = reply.body.data
                                when {
                                    reply.ok && data != null -> {
                                        val parsed = Picc.parseDetect(data)
                                        if (parsed != null) target = parsed
                                        else return@session Scan(null, "El lector detectó una tarjeta que no supo describir. Prueba con una sola tarjeta sobre la antena.")
                                    }
                                    reply.body.code == Picc.CODE_SEVERAL_CARDS ->
                                        return@session Scan(null, "Hay varias tarjetas sobre el lector. Deja solo una y vuelve a escanear.")
                                }
                            }
                            if (target == null && swipe == null && System.nanoTime() >= deadline) break
                        }
                        if (swipe != null) {
                            onStage(Stage.FOUND)
                            return@session Scan(null, null, swipe = swipe, transcript = transcript)
                        }
                        val found = target
                            ?: return@session Scan(null, "No se detectó ninguna tarjeta: ni en el chip, ni sin contacto, ni por la banda. Reintenta.")
                        onStage(Stage.FOUND)
                        onStage(Stage.READING)
                        val channel = ApduChannel { command ->
                            Apdu.refusal(command)?.let { throw PosilException(PosilException.Reason.REFUSED, it) }
                            val reply = client.request(Posil.PICC_APDU, ParcelOut().bytes(command).toByteArray(), 5_000)
                            reply.body.data?.takeIf { reply.ok && it.size >= 2 }
                        }
                        // The reader below an APDU, for tags that do not speak ISO-DEP.
                        val below = Picc.lowChannel(client)
                        val transceiver = object : Core.Transceiver {
                            override fun transceive(command: ByteArray) = asked(command, channel)
                            override fun low(channel: Int, payload: ByteArray) = below.low(channel, payload)
                        }
                        val json = Core.readContactless(
                            found.type, found.uid, found.atqa, found.sak ?: -1, found.ats,
                            transceiver, backups.absolutePath, deepDictionary,
                        )
                        Scan(json, null, viaChip = false, transcript = transcript)
                    } finally {
                        if (target != null) runCatching {
                            client.request(Posil.PICC_REMOVE, ParcelOut().ints('R'.code, target!!.channel).toByteArray(), 3_000)
                        }
                        if (nfcReady) runCatching { client.request(Posil.PICC_CLOSE, timeoutMs = 3_000) }
                        if (msrReady) runCatching { client.request(Posil.MAGCARD_CLOSE, timeoutMs = 3_000) }
                        client.collectSwipes = false
                        while (true) (client.swipes.poll() ?: break).fill(0)
                    }
                }
            }
        } catch (e: ReaderException) {
            Scan(null, problemOf(e))
        } catch (e: PosilException) {
            Scan(null, when (e.reason) {
                PosilException.Reason.REJECTED -> "El lector está en uso por otra app, o esta app no está admitida. Cierra la otra app y reintenta."
                PosilException.Reason.NOT_READY -> "El procesador de la terminal no está listo. Espera unos segundos y reintenta."
                PosilException.Reason.TIMEOUT -> "El lector no respondió a tiempo. Reintenta; si se repite, reinicia la terminal."
                PosilException.Reason.DISCONNECTED -> "Se cortó la conexión con el lector. Vuelve a escanear."
                PosilException.Reason.REFUSED -> "La app se negó a enviar un comando: ${e.message}."
            })
        } catch (e: IOException) {
            Scan(null, "Se cortó la conexión con el lector: ${e.message}.")
        }
    }

    /**
     * Readers the raw APDU console can target. [samSlot] is 1..4 for the terminal's SAM/PSAM
     * sockets (null for the card readers).
     */
    enum class Target(val samSlot: Int?) { CHIP(null), NFC(null), SAM1(1), SAM2(2), SAM3(3), SAM4(4) }

    /** Result of a raw APDU session: card identifiers when known, the answers, or a problem. */
    class Raw(val uid: String?, val atr: String?, val exchanges: List<Exchange>, val problem: String?)

    /**
     * Sends raw APDUs, in order, to the chip or the contactless reader. Blocking; call off the main
     * thread. Same gate as the rest of the app (Apdu.refusal: no PIN without [allowPin]). An APDU
     * that draws no answer is kept with a null response and the next one is still sent, so a
     * mutation sweep runs to the end. Answers are cardholder data: never log them, only return
     * them to the caller.
     */
    fun raw(
        target: Target,
        apdus: List<ByteArray>,
        allowPin: Boolean = false,
        waitMs: Long = 8_000,
        cancelled: () -> Boolean = { false },
    ): Raw = try {
        withClient { client ->
            val transcript = ArrayList<Exchange>()
            var lastAt = 0L
            fun run(channel: ApduChannel) {
                for (command in apdus) {
                    val response = try { channel.exchange(command) } catch (e: Exception) { null }
                    val now = System.nanoTime() / 1_000_000
                    transcript.add(Exchange(command, response, if (lastAt == 0L) 0L else now - lastAt))
                    lastAt = now
                }
            }
            val sam = target.samSlot
            if (sam != null) {
                // SAM/PSAM socket (1..4): raw administration. Deliberately outside Apdu.refusal:
                // the payment-card gate blocks commands (e.g. internal authenticate / PIN) that
                // administering a SAM needs. The caller is responsible for what it sends; a write
                // can change the SAM's keys or state. Slot 0 is re-selected at the end.
                val select = client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(sam.toByte())).toByteArray())
                try {
                    if (!select.ok) {
                        Raw(null, null, emptyList(), "El socket SAM $sam no está disponible (error=${select.error}, code=0x%04X).".format(select.body.code))
                    } else {
                        val open = client.request(Posil.ICC_OPEN)
                        if (!open.ok) {
                            Raw(null, null, emptyList(), "La SAM $sam no abre: ICC_OPEN error=${open.error}, code=0x%04X.".format(open.body.code))
                        } else {
                            val atr = open.body.data?.let { hex(it) }
                            val channel = ApduChannel { command ->
                                val reply = client.request(Posil.ICC_APDU, ParcelOut().bytes(command).toByteArray(), 5_000)
                                reply.body.data?.takeIf { reply.ok && it.size >= 2 }
                            }
                            run(channel)
                            Raw(null, atr, transcript, null)
                        }
                    }
                } finally {
                    runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
                    runCatching { client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(0)).toByteArray()) }
                }
            } else when (target) {
                Target.CHIP -> Icc.readIfPresent(client, allowPinVerify = allowPin) { atr, channel ->
                    run(channel)
                    Raw(null, hex(atr), transcript, null)
                } ?: Raw(null, null, emptyList(), "No hay tarjeta en la ranura del chip. Insértala y reintenta.")
                else -> Picc.read(client, waitMs = waitMs, cancelled = cancelled) { t, channel, _ ->
                    run(channel)
                    Raw(hex(t.uid), null, transcript, null)
                }
            }
        }
    } catch (e: ReaderException) {
        Raw(null, null, emptyList(), problemOf(e))
    } catch (e: PosilException) {
        Raw(null, null, emptyList(), "El lector falló: ${e.message ?: e.reason}.")
    } catch (e: IOException) {
        Raw(null, null, emptyList(), "Se cortó la conexión con el lector: ${e.message}.")
    }

    /** One SAM/PSAM socket as the reader sees it: slot 1..4, detected, opened (ATR) or why not. */
    class SamSlot(val slot: Int, val available: Boolean, val present: Boolean, val open: Boolean, val atr: String?, val note: String)

    private fun samParams(paramsHex: String): ByteArray {
        val clean = paramsHex.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        require(clean.length % 2 == 0) { "slot_params hex impar" }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    /**
     * SELECT_SLOT + DETECT (+ OPEN for the ATR) on the SAM/PSAM sockets 1..4; leaves slot 0
     * selected. Blocking: call off the main thread. No APDU is sent to a SAM here.
     */
    fun samProbe(paramsHex: String = ""): List<SamSlot> = withClient { client ->
        val params = samParams(paramsHex)
        (1..4).map { slot ->
            val sel = client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(slot.toByte()) + params).toByteArray())
            if (!sel.ok) {
                SamSlot(slot, available = false, present = false, open = false, atr = null,
                    note = "no disponible (code=0x%04X)".format(sel.body.code))
            } else try {
                val det = client.request(Posil.ICC_DETECT)
                if (!det.ok) {
                    SamSlot(slot, available = true, present = false, open = false, atr = null,
                        note = "vacío (code=0x%04X)".format(det.body.code))
                } else {
                    val op = client.request(Posil.ICC_OPEN)
                    if (!op.ok) {
                        SamSlot(slot, available = true, present = true, open = false, atr = null,
                            note = "presente · ICC_OPEN error=${op.error} code=0x%04X".format(op.body.code))
                    } else {
                        runCatching { client.request(Posil.ICC_CLOSE, timeoutMs = 3_000) }
                        val atr = op.body.data?.let { hex(it) }
                        SamSlot(slot, available = true, present = true, open = true, atr = atr,
                            note = "presente · ATR $atr")
                    }
                }
            } finally {
                runCatching { client.request(Posil.ICC_SELECT_SLOT, ParcelOut().bytes(byteArrayOf(0)).toByteArray()) }
            }
        }
    }

    /** A swipe's summary, or a sentence for the user saying why there is none. */
    class Swipe(val summary: Msr.Summary?, val problem: String?)

    /**
     * Waits up to [waitMs] for a card to be swiped through the magnetic stripe reader. Blocking:
     * call it off the main thread. Only the summary leaves the reader module; the track itself
     * is never logged, stored or returned.
     */
    fun swipe(waitMs: Long = 30_000, cancelled: () -> Boolean): Swipe = try {
        Swipe(withClient { client -> Msr.read(client, waitMs = waitMs, cancelled = cancelled) }, null)
    } catch (e: ReaderException) {
        Swipe(null, when (e.problem) {
            ReaderException.Problem.NO_CARD -> "No se detectó ningún deslizamiento. Pasa la tarjeta por la ranura de un solo movimiento y vuelve a intentar."
            ReaderException.Problem.OPEN_FAILED -> "El lector de banda no se pudo abrir (${e.message}). Espera unos segundos y reintenta."
            ReaderException.Problem.CANCELLED -> "Lectura cancelada."
            else -> "El lector de banda falló: ${e.message}."
        })
    } catch (e: PosilException) {
        Swipe(null, when (e.reason) {
            PosilException.Reason.REJECTED -> "El lector está en uso por otra app, o esta app no está admitida. Cierra la otra app y reintenta."
            PosilException.Reason.NOT_READY -> "El procesador de la terminal no está listo. Espera unos segundos y reintenta."
            PosilException.Reason.TIMEOUT -> "El lector no respondió a tiempo. Reintenta; si se repite, reinicia la terminal."
            PosilException.Reason.DISCONNECTED -> "Se cortó la conexión con el lector. Vuelve a intentar."
            PosilException.Reason.REFUSED -> "La app se negó a enviar un comando: ${e.message}."
        })
    } catch (e: IOException) {
        Swipe(null, "Se cortó la conexión con el lector: ${e.message}.")
    }

    /** Outcome of sending the NIP to the chip. [sw] is the card's status word, in hex. */
    class ChipPin(val ok: Boolean, val message: String, val aid: String?, val sw: String?)

    /**
     * Chip + NIP: inserts no card itself. With the card in the contact slot this re-selects the
     * card's payment application (public AID list, the same the core tries when a chip has no
     * PSE) and sends an offline plaintext PIN VERIFY (`00 20 00 80 08 <block>`). Blocking: call
     * it off the main thread. [pinBlock] belongs to the caller, who must zero it afterwards; the
     * PIN is never logged, stored or returned.
     */
    fun verifyChipPin(pinBlock: ByteArray): ChipPin = try {
        withClient { client ->
            Icc.readIfPresent(client, allowPinVerify = true) { _, channel ->
                val aid = PAYMENT_AIDS.firstOrNull { candidate ->
                    val answer = channel.exchange(selectApplication(candidate))
                    answer != null && answer.size >= 2 &&
                        (answer[answer.size - 2].toInt() and 0xff) == 0x90 &&
                        (answer[answer.size - 1].toInt() and 0xff) == 0x00
                }
                if (aid == null) {
                    ChipPin(false, "La tarjeta no ofreció ninguna aplicación de pago conocida.", null, null)
                } else {
                    val command = Apdu.verifyPlain(pinBlock)
                    val answer = try {
                        channel.exchange(command)
                    } finally {
                        command.fill(0)
                    }
                    val aidHex = aid.joinToString("") { "%02X".format(it) }
                    if (answer == null || answer.size < 2) {
                        ChipPin(false, "La tarjeta no respondió a la verificación del NIP.", aidHex, null)
                    } else {
                        val sw1 = answer[answer.size - 2].toInt() and 0xff
                        val sw2 = answer[answer.size - 1].toInt() and 0xff
                        val sw = "%02X%02X".format(sw1, sw2)
                        when {
                            sw1 == 0x90 && sw2 == 0x00 -> ChipPin(true, "NIP correcto.", aidHex, sw)
                            sw1 == 0x63 && (sw2 and 0xF0) == 0xC0 -> {
                                val tries = sw2 and 0x0F
                                val message = if (tries == 0) "NIP bloqueado: la tarjeta ya no tiene intentos."
                                else "NIP incorrecto · quedan $tries intento(s)."
                                ChipPin(false, message, aidHex, sw)
                            }
                            else -> ChipPin(false, "La tarjeta respondió $sw a la verificación del NIP.", aidHex, sw)
                        }
                    }
                }
            }
        } ?: ChipPin(false, "No hay tarjeta en la ranura del chip. Insértala y reintenta.", null, null)
    } catch (e: ReaderException) {
        ChipPin(false, "El lector de chip falló (${e.message}). Retira la tarjeta y reintenta.", null, null)
    } catch (e: PosilException) {
        ChipPin(false, when (e.reason) {
            PosilException.Reason.REJECTED -> "El lector está en uso por otra app, o esta app no está admitida. Cierra la otra app y reintenta."
            PosilException.Reason.NOT_READY -> "El procesador de la terminal no está listo. Espera unos segundos y reintenta."
            PosilException.Reason.TIMEOUT -> "El lector no respondió a tiempo. Reintenta; si se repite, reinicia la terminal."
            PosilException.Reason.DISCONNECTED -> "Se cortó la conexión con el lector. Reintenta."
            PosilException.Reason.REFUSED -> "La app se negó a enviar el comando: ${e.message}."
        }, null, null)
    } catch (e: IOException) {
        ChipPin(false, "Se cortó la conexión con el lector: ${e.message}.", null, null)
    }

    private fun selectApplication(aid: ByteArray): ByteArray =
        byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, aid.size.toByte()) + aid + byteArrayOf(0x00)

    /** Public payment AIDs, in the same order as the core's reading.rs. */
    private val PAYMENT_AIDS: List<ByteArray> = listOf(
        "A0000000031010", "A0000000032010", "A0000000041010", "A0000000043060",
        "A00000002501", "A0000007241010", "A0000001523010", "A0000000651010", "A000000333010101",
    ).map { text -> ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() } }

    /**
     * Prints a raster on the thermal printer. Blocking: call it off the main thread. Returns
     * `null` on success, or a sentence for the user saying why nothing (or not everything) printed.
     */
    fun print(raster: ByteArray): String? {
        return try {
            withClient { client ->
                Printer.print(client, raster)
            }
            null
        } catch (e: Printer.PrintException) {
            when (e.problem) {
                Printer.Problem.NO_PAPER -> "No hay papel. Coloca un rollo y vuelve a imprimir."
                Printer.Problem.TOO_HOT -> "La impresora está muy caliente. Espera unos minutos y vuelve a intentar."
                Printer.Problem.NO_PRINTER, Printer.Problem.REFUSED -> "El aparato no reporta una impresora."
                Printer.Problem.STATUS_UNKNOWN -> "La impresora no informó su estado; no se imprimió."
                Printer.Problem.FAILED -> "La impresión falló: ${e.message}."
            }
        } catch (e: PosilException) {
            when (e.reason) {
                PosilException.Reason.REJECTED -> "El lector está en uso por otra app, o esta app no está admitida. Cierra la otra app y reintenta."
                PosilException.Reason.NOT_READY -> "El procesador de la terminal no está listo. Espera unos segundos y reintenta."
                PosilException.Reason.TIMEOUT -> "La impresora no respondió a tiempo."
                PosilException.Reason.DISCONNECTED -> "Se cortó la conexión con la impresora; el ticket puede haber salido incompleto."
                PosilException.Reason.REFUSED -> "La app se negó a enviar un comando: ${e.message}."
            }
        } catch (e: IOException) {
            "Se cortó la conexión con la impresora: ${e.message}."
        }
    }
}
