package cc.iwakura.knownfc

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cc.iwakura.knownfc.Pulso.Weight
import cc.iwakura.total3.posil.Apdu
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Shows whether the device's reader is reachable and opens knowNFC backups. Reading a card
 * needs the system image to admit this app (docs/DEVICE.md); until then the app says so.
 */
class MainActivity : Activity() {
    private lateinit var content: LinearLayout
    private lateinit var root: FrameLayout
    private var scan: ScanView? = null
    private var front: FrontDisplay? = null
    private var onHome = true
    /** The card on screen, kept so the receipt view can return to it. */
    private var shownCard: JSONObject? = null
    private var printing = false
    /** Set to stop the scan that owns it; each scan gets its own. */
    private var scanCancelled: AtomicBoolean? = null
    /** APDU exchanges of the last successful read (for the EMVy export). */
    private var lastTranscript: List<Reader.Exchange> = emptyList()
    /** Backup file behind the card on screen, when there is one. */
    private var shownFile: File? = null
    private var consoleOpen = false
    private var optionsOpen = false
    private var apduTarget = Reader.Target.NFC
    private var consoleTranscript: List<Reader.Exchange> = emptyList()
    private var consoleAtr: String? = null
    private var consoleDraft = ""
    private var consoleMutations: List<ByteArray> = emptyList()
    private var consoleMutationNote = ""
    private var samOpen = false
    private var samLast = ""
    /** The card on screen was read through the contact chip reader (allows chip + NIP). */
    private var lastViaChip = false
    /** NIP screen state: digits typed so far, up to 4. Never logged or saved. */
    private var pinDigits = StringBuilder()
    private var pinDots: TextView? = null
    private var pinOpen = false
    private var pinBusy = false
    /** Theme choice survives restarts; unknown ids fall back to [Themes.DEFAULT]. */
    private val prefs by lazy { getSharedPreferences("sigint", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Pulso.use(Themes.byId(prefs.getString(KEY_THEME, null)))
        window.statusBarColor = Pulso.VOID
        window.navigationBarColor = Pulso.VOID
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(44), dp(16), dp(28))
        }
        root = FrameLayout(this).apply {
            background = GridBackdrop(resources.displayMetrics.density)
            addView(ScrollView(this@MainActivity).apply { addView(content) })
        }
        // The app draws under the system bars; keep the end of every screen above the navigation buttons.
        content.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            view.setPadding(dp(16), dp(20) + bars.top, dp(16), dp(40) + bars.bottom)
            insets
        }
        content.clipToPadding = false
        setContentView(root)
        showHome()
        intent?.getStringExtra(EXTRA_OPEN)?.let { showBackup(File(it)) }
        if (intent?.getBooleanExtra(EXTRA_SELFTEST, false) == true) selfTest()
        if (intent?.getBooleanExtra(EXTRA_PIN, false) == true) showPinPad(null)
        if (intent?.getBooleanExtra(EXTRA_RECEIPT, false) == true) shownCard?.let { showReceipt(it) }
        if (intent?.getBooleanExtra(EXTRA_SCAN, false) == true) showScan(Reader.relayAccess().allowed)
        if (intent?.getBooleanExtra(EXTRA_SWIPE, false) == true) showSwipe()
    }

    private fun backupsDir(): File = File(getExternalFilesDir(null), "backups").apply { mkdirs() }

    // ------------------------------------------------------------------------------------ home

    private fun showHome() {
        onHome = true
        pinOpen = false
        lastViaChip = false
        consoleOpen = false
        samOpen = false
        optionsOpen = false
        lastTranscript = emptyList()
        shownFile = null
        consoleDraft = ""
        consoleMutations = emptyList()
        consoleMutationNote = ""
        content.removeAllViews()
        content.addView(label(getString(R.string.app_name).uppercase(), 42f, Pulso.NEON, Weight.BOLD, 0.12f).also {
            Pulso.glitch(it, resources.displayMetrics.density)
        })
        content.addView(label("// CLIP TOTAL 3 · LECTOR DE TARJETAS", 11f, Pulso.MUTED, Weight.MONO, 0.08f).pad(top = 6))

        val access = Reader.relayAccess()
        Log.i(TAG, "relay allowed=${access.allowed} detail=${access.detail}; standard nfc ${Reader.standardNfc(this)}")
        val state = if (access.allowed) Pulso.CYAN else Pulso.AMBER
        content.addView(plate(state) {
            addView(header("LECTOR", state))
            addView(label(if (access.allowed) "EN LÍNEA" else "SIN ACCESO", 24f, state, Weight.BOLD, 0.06f).pad(top = 10))
            addView(label(
                if (access.allowed) "El lector del aparato responde. ESCANEAR detecta solo el chip, el contacto o la banda y sigue el flujo que corresponda."
                else "La imagen del sistema todavía no admite esta app. Por ahora solo se pueden abrir respaldos.",
                14f, Pulso.TEXT,
            ).pad(top = 6))
        }, below(22))

        content.addView(button("ESCANEAR", filled = true) { showScan(access.allowed) }, below(14))
        if (access.allowed) content.addView(button("CONSOLA APDU", filled = false) { showApduConsole() }, below(10))
        if (access.allowed) content.addView(button("SAM / PSAM", filled = false) { showSam() }, below(10))
        content.addView(button("OPCIONES", filled = false) { showOptions() }, below(10))

        val files = backupsDir().listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedByDescending { it.name }.orEmpty()
        content.addView(header("RESPALDOS", Pulso.CYAN, files.size.toString().padStart(2, '0')), below(26))
        if (files.isEmpty()) {
            content.addView(label("No hay respaldos en el aparato.", 14f, Pulso.MUTED).pad(top = 12))
        }
        for (file in files) content.addView(backupRow(file), below(10))

        content.addView(button("ABRIR ARCHIVO", filled = false) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }, PICK_FILE)
        }, below(18))

        val version = packageManager.getPackageInfo(packageName, 0).versionName
        content.addView(label("v$version · núcleo knowNFC", 10f, Pulso.FAINT, Weight.MONO, 0.08f).apply {
            gravity = Gravity.END
        }.pad(top = 18))
    }

    /** One backup in the list: what card it is, its identifier and when it was saved. */
    private fun backupRow(file: File): View {
        val card = describe(file)
        val broken = card == null || card.has("error")
        val edge = if (broken) Pulso.DANGER else Pulso.LINE
        return plate(null, edge, Pulso.RAISED) {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(if (broken) "Archivo ilegible" else card!!.getString("title"), 16f,
                    if (broken) Pulso.DANGER else Pulso.TEXT, Weight.SEMIBOLD))
                val uid = card?.optString("uid").orEmpty()
                addView(label(if (uid.isEmpty()) file.name else uid, 12f, Pulso.CYAN, Weight.MONO).pad(top = 5))
                savedAt(file)?.let { addView(label(it, 11f, Pulso.MUTED, Weight.MONO).pad(top = 3)) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(label("›", 26f, Pulso.NEON, Weight.BOLD))
            isClickable = true
            setOnClickListener { showBackup(file) }
            setOnLongClickListener {
                confirmDelete(file, "BORRAR RESPALDO", file.name) { showHome() }
                true
            }
        }
    }

    /** Backups are named `capture-<unix seconds>-<uid>-<n>.json` by the core. */
    private fun savedAt(file: File): String? {
        val seconds = file.name.split('-').getOrNull(1)?.toLongOrNull() ?: return null
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(seconds * 1000))
    }

    private fun describe(file: File): JSONObject? = try {
        JSONObject(Core.describeBackup(file.absolutePath))
    } catch (e: Throwable) {
        Log.e(TAG, "core failed on ${file.name}", e)
        null
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != PICK_FILE || resultCode != RESULT_OK || uri == null) return
        // The core reads a path, so the picked document is copied into the app's cache first.
        val copy = File(cacheDir, "picked.json")
        try {
            contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "no se pudo abrir el archivo" }
                copy.outputStream().use { input.copyTo(it) }
            }
            showBackup(copy)
        } catch (e: Exception) {
            showError("No se pudo abrir el archivo: ${e.message}")
        }
    }

    /** Reads a made-up chip through the core and shows it; the backup goes to the cache, not the list. */
    private fun selfTest() {
        val directory = File(cacheDir, "selftest").apply { deleteRecursively() }
        val handedOver = mutableListOf<ByteArray>()
        val json = JSONObject(SelfTest.readSyntheticChip(directory, handedOver))
        if (json.has("error")) return showError(json.getString("error"), "AUTOPRUEBA")
        val saved = json.optString("saved")
        val fullNumber = "4111111111111111"
        val leaked = json.toString().replace(" ", "").contains(fullNumber) ||
            (saved.isNotEmpty() && File(saved).readText().contains(fullNumber))
        val zeroed = handedOver.all { answer -> answer.all { it == 0.toByte() } }
        Log.i(TAG, "selftest: title=${json.optString("title")} apdus=${handedOver.size} saved=${saved.isNotEmpty()} " +
            "numberTruncated=${!leaked} answersZeroed=$zeroed saveError=${json.optString("save_error")}")
        showCard(json)
        content.addView(note("Autoprueba con una tarjeta inventada: no viene del lector."), 1)
    }

    // ------------------------------------------------------------------------------------ scan

    /**
     * The full-screen view shown while the reader works. With access to the reader it follows a
     * real read; without it the view runs as a demonstration and says so.
     */
    private fun showScan(readerAllowed: Boolean) {
        val view = openScanView(demo = !readerAllowed)
        Log.i(TAG, "scan view shown: demo=${!readerAllowed}")
        if (readerAllowed) startScan(view)
    }

    /** The same view while the magnetic stripe reader waits for a swipe. */
    private fun showSwipe() {
        val view = openScanView(demo = false).apply {
            searchingTitle = "DESLIZA LA TARJETA"
            searchingLog = listOf("> lector de banda abierto", "> pistas 1 · 2 · 3", "> esperando deslizamiento…")
        }
        val cancelled = AtomicBoolean(false).also { scanCancelled = it }
        thread(name = "swipe") {
            val result = try {
                Reader.swipe(cancelled = { cancelled.get() })
            } catch (e: Throwable) {
                Log.e(TAG, "swipe crashed", e)
                Reader.Swipe(null, "La lectura falló: ${e.message}.")
            }
            // Lengths and flags only: never the number, not even truncated.
            Log.i(TAG, "swipe result: ${result.problem ?: "${result.summary!!.lengthsOnly()} number=${result.summary.maskedNumber != null}"}")
            view.progress = 1f
            view.phase = if (result.problem == null) ScanView.Phase.DONE else ScanView.Phase.FAILED
            if (cancelled.get()) return@thread
            Thread.sleep(if (result.problem == null) 900 else 1400)
            runOnUiThread {
                if (cancelled.get() || scan !== view) return@runOnUiThread
                closeScan()
                if (result.problem != null) showError(result.problem, "NO SE PUDO LEER") else showCard(swipeCard(result.summary!!))
            }
        }
    }

    /** A swipe's summary in the card layout the core uses. A swipe is never saved as a backup. */
    private fun swipeCard(summary: cc.iwakura.total3.posil.Msr.Summary): JSONObject {
        val network = when (summary.leadingDigits) {
            4 -> "Visa"
            5, 2 -> "Mastercard"
            3 -> "American Express / otras"
            6 -> "Discover / UnionPay / otras"
            else -> "Tarjeta"
        }
        fun row(label: String, value: String) = JSONArray().put(label).put(value)
        val fields = JSONArray()
        val number = summary.maskedNumber
        if (number != null) {
            fields.put(row("Número", number))
            fields.put(row("Dígitos", summary.digitCount.toString()))
            fields.put(row("Dígito verificador", if (summary.luhnValid) "correcto" else "incorrecto"))
        } else {
            fields.put(row("Número", "no se reconoció en la pista"))
        }
        fields.put(row("Nombre", if (summary.nameHidden) "presente, oculto" else "no viene en la banda"))
        fields.put(row("Vencimiento", if (summary.expiryHidden) "presente, oculto" else "no se reconoció"))
        val tracks = JSONArray()
        summary.trackLengths.forEachIndexed { i, length ->
            tracks.put(row("Pista ${i + 1}", if (length > 0) "$length B" else "vacía"))
        }
        val sections = JSONArray()
            .put(JSONObject().put("title", "Banda magnética").put("layout", "fields").put("rows", fields))
            .put(JSONObject().put("title", "Pistas leídas").put("layout", "pairs").put("rows", tracks))
            .put(JSONObject().put("title", "Sobre esta lectura").put("layout", "notes").put("rows", JSONArray().put(JSONArray().put(
                "La banda trae el número completo, el nombre y el vencimiento. Aquí solo se muestra el número recortado; la pista no se guarda ni se registra."))))
        return JSONObject()
            .put("title", if (number != null) "$network · Banda magnética" else "Banda magnética")
            .put("subtitle", "Banda magnética  /  ISO 7811")
            .put("complete", number != null)
            .put("sections", sections)
    }

    private fun openScanView(demo: Boolean): ScanView {
        closeScan()
        val view = ScanView(this).apply {
            setBackgroundColor(Pulso.VOID)
            this.demo = demo
            isClickable = true
        }
        scan = view
        // The customer-facing display mirrors the scan while it lasts.
        front = FrontDisplay(this) { view.phase }.also { it.start() }
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(label("‹ CANCELAR", 12f, Pulso.CYAN, Weight.MONO, 0.1f).apply {
            tag = SCAN_CANCEL
            setBackgroundColor(Pulso.VOID)
            setPadding(dp(16), dp(48), dp(24), dp(14))
            setOnClickListener { closeScan() }
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        return view
    }

    private fun startScan(view: ScanView) {
        val cancelled = AtomicBoolean(false).also { scanCancelled = it }
        thread(name = "scan") {
            var commands = 0
            val result = try {
                Reader.scan(
                    backupsDir(),
                    cancelled = { cancelled.get() },
                    deepDictionary = prefs.getBoolean(KEY_DICT, false),
                    onSearch = { title, log ->
                        runOnUiThread {
                            if (!cancelled.get()) {
                                view.searchingTitle = title
                                view.searchingLog = log
                                view.phase = ScanView.Phase.SEARCHING
                            }
                        }
                    },
                    onStage = { stage ->
                        view.phase = when (stage) {
                            Reader.Stage.WAITING -> ScanView.Phase.SEARCHING
                            Reader.Stage.FOUND -> ScanView.Phase.FOUND
                            Reader.Stage.READING -> ScanView.Phase.READING
                        }
                    },
                    onCommand = { command ->
                        view.feed(command)
                        // The number of exchanges is not known beforehand; a full read takes about 40.
                        view.progress = minOf(0.95f, ++commands / 40f)
                    },
                )
            } catch (e: Throwable) {
                Log.e(TAG, "scan crashed", e)
                Reader.Scan(null, "La lectura falló: ${e.message}.")
            }
            val card = result.json?.let { runCatching { JSONObject(it) }.getOrNull() }
            val problem = result.problem ?: card?.optString("error")?.takeIf { it.isNotEmpty() }
                ?: if (card == null) "El núcleo no devolvió una tarjeta." else null
            // Log what happened without identifiers: the title and counts only.
            Log.i(TAG, "scan result: ${problem ?: "card title=${card!!.optString("title")} complete=${card.optBoolean("complete")} saved=${card.has("saved")}"} apdus=$commands")
            view.progress = 1f
            view.phase = if (problem == null) ScanView.Phase.DONE else ScanView.Phase.FAILED
            if (cancelled.get()) return@thread
            // Leave the closing phase on screen for a moment before showing the result.
            Thread.sleep(if (problem == null) 900 else 1400)
            runOnUiThread {
                if (cancelled.get() || scan !== view) return@runOnUiThread
                closeScan()
                when {
                    problem != null -> showError(problem, "NO SE PUDO LEER")
                    result.swipe != null -> {
                        lastViaChip = false
                        lastTranscript = emptyList()
                        shownFile = null
                        showCard(swipeCard(result.swipe))
                        content.addView(note("Leída por la banda magnética; la pista no se guarda."), below(10))
                    }
                    else -> {
                        lastViaChip = result.viaChip
                        lastTranscript = result.transcript
                        shownFile = card!!.optString("saved").takeIf { it.isNotEmpty() }?.let { File(it) }
                        showCard(card)
                        card.optString("save_error").takeIf { it.isNotEmpty() }?.let {
                            content.addView(note("El respaldo no se guardó: $it"), 1)
                        }
                        // Chip found: the chip flow continues into the NIP pad.
                        if (result.viaChip && Reader.relayAccess().allowed) showPinPad(card)
                    }
                }
            }
        }
    }

    private fun closeScan() {
        scanCancelled?.set(true)
        scanCancelled = null
        scan?.let { root.removeView(it) }
        root.findViewWithTag<View>(SCAN_CANCEL)?.let { root.removeView(it) }
        scan = null
        front?.stop()
        front = null
    }

    override fun onStop() {
        super.onStop()
        closeScan()
    }

    // ------------------------------------------------------------------------------------ card

    private fun showBackup(file: File) {
        lastViaChip = false
        lastTranscript = emptyList()
        shownFile = file
        val json = describe(file)
        if (json == null) return showError("El núcleo no pudo leer el respaldo.")
        if (json.has("error")) return showError(json.getString("error"))
        showCard(json)
        Log.i(TAG, "shown backup: title=${json.getString("title")} sections=${json.getJSONArray("sections").length()}")
    }

    private fun showCard(json: JSONObject) {
        onHome = false
        pinOpen = false
        shownCard = json
        content.removeAllViews()
        content.addView(backLink("RESPALDOS") { showHome() })
        // Titles read "Product · Network": the first part is the headline, the rest a tag under it.
        val title = json.getString("title").split(" · ", limit = 2)
        content.addView(label(title[0].uppercase(), 28f, Pulso.NEON, Weight.BOLD, 0.04f).also {
            Pulso.glitch(it, resources.displayMetrics.density)
        })
        title.getOrNull(1)?.let {
            content.addView(label(it.uppercase(), 15f, Pulso.CYAN, Weight.SEMIBOLD, 0.22f).pad(top = 6))
        }
        json.optString("subtitle").takeIf { it.isNotEmpty() }?.let {
            content.addView(label(it, 12f, Pulso.MUTED, Weight.MONO).pad(top = 8))
        }

        val complete = json.getBoolean("complete")
        val state = if (complete) Pulso.CYAN else Pulso.AMBER
        content.addView(plate(state) {
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label("UID", 11f, Pulso.MUTED, Weight.SEMIBOLD, 0.2f),
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(label(if (complete) "■ LECTURA COMPLETA" else "▲ LECTURA PARCIAL", 10f, state, Weight.MONO, 0.08f))
            })
            addView(label(json.optString("uid").ifEmpty { "sin identificador" }, 19f, Pulso.TEXT, Weight.MONO).apply {
                setTextIsSelectable(true)
            }.pad(top = 8))
        }, below(16))

        content.addView(button("IMPRIMIR TICKET", filled = false) { showReceipt(json) }, below(12))
        if (lastViaChip && Reader.relayAccess().allowed) {
            content.addView(button("VERIFICAR NIP", filled = false) { showPinPad(json) }, below(10))
        }
        content.addView(button("EXPORTAR A EMVY", filled = false) {
            val report = try {
                EmvyExport.exportCard(this, shownFile, lastTranscript)
            } catch (e: Exception) {
                Log.e(TAG, "emvy export failed", e)
                "Error: ${e.message}"
            }
            Log.i(TAG, "emvy export: ${report.lineSequence().firstOrNull() ?: "vacío"}")
            showEmvyResult(report) { shownCard?.let { showCard(it) } ?: showHome() }
        }, below(10))
        shownFile?.let { file ->
            content.addView(button("BORRAR RESPALDO", filled = false) {
                confirmDelete(file, "BORRAR RESPALDO", file.name) { showHome() }
            }, below(10))
        }

        val sections = json.getJSONArray("sections")
        for (i in 0 until sections.length()) addSection(sections.getJSONObject(i))
    }

    // --------------------------------------------------------------------------------- chip + NIP

    /**
     * NIP entry for a chip already read. The PIN is typed on this screen (the terminal's own PIN
     * pad is closed to apps), sent to the card with an offline plaintext VERIFY and never kept.
     */
    private fun showPinPad(card: JSONObject?) {
        onHome = false
        pinOpen = true
        pinBusy = false
        pinDigits = StringBuilder()
        content.removeAllViews()
        content.addView(backLink("TARJETA") { card?.let { showCard(it) } ?: showHome() })
        content.addView(label("NIP", 30f, Pulso.NEON, Weight.BOLD, 0.1f).also {
            Pulso.glitch(it, resources.displayMetrics.density)
        })
        content.addView(label("// CHIP + NIP · VERIFICACIÓN OFFLINE", 11f, Pulso.MUTED, Weight.MONO, 0.08f).pad(top = 6))

        val dots = label("", 34f, Pulso.TEXT, Weight.MONO, 0.25f)
        pinDots = dots
        content.addView(plate(Pulso.CYAN) {
            addView(header("NIP DE LA TARJETA", Pulso.CYAN))
            addView(dots.pad(top = 12))
            addView(label("4 dígitos. Se envían solo a la tarjeta con VERIFY (00 20 00 80 08); no se guardan ni se registran.",
                12f, Pulso.MUTED).pad(top = 8))
        }, below(14))

        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "⌫", "0", "OK")
        for (row in keys.chunked(3)) {
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                row.forEachIndexed { i, key ->
                    addView(pinKey(key), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > 0) marginStart = dp(8)
                    })
                }
            }, below(8))
        }
        renderPin()
    }

    private fun pinKey(key: String): View = label(key, 22f,
        if (key == "OK") Pulso.VOID else Pulso.CYAN, Weight.BOLD, 0.04f).apply {
        background = if (key == "OK") CutPlate(resources.displayMetrics.density, Pulso.NEON, Pulso.NEON, cut = 10f)
        else CutPlate(resources.displayMetrics.density, Pulso.PANEL, Pulso.CYAN, cut = 10f)
        gravity = Gravity.CENTER
        setPadding(0, dp(14), 0, dp(14))
        isClickable = true
        setOnClickListener { onPinKey(key) }
    }

    private fun onPinKey(key: String) {
        if (pinBusy) return
        when (key) {
            "⌫" -> if (pinDigits.isNotEmpty()) pinDigits.deleteCharAt(pinDigits.length - 1)
            "OK" -> {
                if (pinDigits.length == 4) { submitPin(); return }
                else { pinDots?.let { it.text = "INGRESA 4 DÍGITOS"; it.setTextColor(Pulso.AMBER) }; return }
            }
            else -> if (pinDigits.length < 4) pinDigits.append(key)
        }
        renderPin()
    }

    private fun renderPin() {
        pinDots?.let {
            it.setTextColor(Pulso.TEXT)
            it.text = (0 until 4).joinToString("  ") { i -> if (i < pinDigits.length) "●" else "○" }
        }
    }

    private fun submitPin() {
        pinBusy = true
        val pin = pinDigits.toString().toCharArray()
        pinDigits.setLength(0)
        renderPin()
        val block = try {
            Apdu.pinBlockFormat2(pin)
        } catch (e: Exception) {
            pin.fill('\u0000')
            pinBusy = false
            pinDots?.text = "NIP inválido"
            pinDots?.setTextColor(Pulso.DANGER)
            return
        }
        pin.fill('\u0000')
        pinDots?.let { it.setTextColor(Pulso.CYAN); it.text = "ENVIANDO A LA TARJETA…" }
        thread(name = "chip-pin") {
            val result = try {
                Reader.verifyChipPin(block)
            } catch (e: Throwable) {
                Log.e(TAG, "chip pin crashed", e)
                Reader.ChipPin(false, "La verificación falló: ${e.message}.", null, null)
            } finally {
                block.fill(0)
            }
            // Never the PIN itself: outcome, application and status word only.
            Log.i(TAG, "chip pin: ok=${result.ok} aid=${result.aid} sw=${result.sw}")
            runOnUiThread { if (pinOpen) showPinResult(result) }
        }
    }

    private fun showPinResult(result: Reader.ChipPin) {
        onHome = false
        pinOpen = true
        pinBusy = false
        content.removeAllViews()
        content.addView(backLink("TARJETA") { shownCard?.let { showCard(it) } ?: showHome() })
        content.addView(label("RESULTADO NIP", 26f, Pulso.NEON, Weight.BOLD, 0.08f))
        val color = if (result.ok) Pulso.CYAN else Pulso.AMBER
        content.addView(plate(color) {
            addView(header(if (result.ok) "NIP CORRECTO" else "VERIFICACIÓN DE NIP", color))
            addView(label(result.message, 18f, Pulso.TEXT, Weight.SEMIBOLD).pad(top = 10))
            result.aid?.let { aid ->
                addView(label("Aplicación  ${aid.chunked(2).joinToString(" ")}", 12f, Pulso.MUTED, Weight.MONO).pad(top = 8))
            }
            result.sw?.let { sw ->
                addView(label("Respuesta de la tarjeta (SW)  $sw", 12f, Pulso.MUTED, Weight.MONO).pad(top = 4))
            }
        }, below(16))
        content.addView(button("PROBAR OTRO NIP", filled = false) { showPinPad(shownCard) }, below(10))
        content.addView(note("El NIP se escribió aquí y viajó solo a la tarjeta (VERIFY 00 20 00 80 08). No queda copia en el respaldo ni en el log."), below(14))
        Log.i(TAG, "pin result shown: ok=${result.ok} sw=${result.sw}")
    }

    // --------------------------------------------------------------------------------- receipt

    /** The receipt exactly as it would print, with the button that sends it to the printer. */
    private fun showReceipt(card: JSONObject) {
        onHome = false
        val version = packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        val receipt = Receipt(this).draw(card, getString(R.string.app_name), version)
        content.removeAllViews()
        content.addView(backLink("TARJETA") { showCard(card) })
        content.addView(View(this).apply { tag = RECEIPT })
        content.addView(label("TICKET", 28f, Pulso.NEON, Weight.BOLD, 0.1f).also {
            Pulso.glitch(it, resources.displayMetrics.density)
        })
        content.addView(label("384 puntos · ${receipt.height} líneas · ${"%.1f".format(Locale.US, receipt.height / 80f)} cm de papel",
            12f, Pulso.MUTED, Weight.MONO).pad(top = 8))

        val status = label("", 14f, Pulso.TEXT)
        val print = button("IMPRIMIR", filled = true) { startPrint(receipt, status) }
        content.addView(print, below(16))
        content.addView(status.pad(top = 12))

        content.addView(header("VISTA PREVIA", Pulso.CYAN), below(22))
        content.addView(ImageView(this).apply {
            setImageBitmap(receipt)
            adjustViewBounds = true
            setBackgroundColor(android.graphics.Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }, below(10))
        Log.i(TAG, "receipt shown: ${receipt.width}x${receipt.height}")
    }

    private fun startPrint(receipt: Bitmap, status: TextView) {
        if (printing) return
        printing = true
        status.setTextColor(Pulso.CYAN)
        status.text = "Imprimiendo…"
        thread(name = "print") {
            val problem = try {
                Reader.print(Receipt.raster(receipt))
            } catch (e: Throwable) {
                Log.e(TAG, "print crashed", e)
                "La impresión falló: ${e.message}."
            }
            Log.i(TAG, "print result: ${problem ?: "ok"}")
            runOnUiThread {
                printing = false
                status.setTextColor(if (problem == null) Pulso.CYAN else Pulso.AMBER)
                status.text = problem ?: "Ticket impreso."
            }
        }
    }

    private fun addSection(section: JSONObject) {
        val rows = section.getJSONArray("rows")
        val layout = section.getString("layout")
        val count = if (layout == "ledger" || layout == "pairs") rows.length().toString().padStart(2, '0') else null
        content.addView(header(section.getString("title").uppercase(), Pulso.CYAN, count), below(24))
        when (layout) {
            "notes" -> for (i in 0 until rows.length()) content.addView(note(rows.getJSONArray(i).getString(0)), below(10))
            else -> content.addView(plate(null) {
                for (i in 0 until rows.length()) {
                    if (i > 0) addView(hairline(), below(10))
                    val row = rows.getJSONArray(i)
                    addView(when (layout) {
                        "ledger" -> ledgerRow(row)
                        "pairs" -> pairRow(row)
                        else -> fieldRow(row)
                    }, below(if (i > 0) 10 else 0))
                }
            }, below(10))
        }
    }

    /** `[what, when, amount, balance]`: the movement on the left, the money on the right. */
    private fun ledgerRow(row: JSONArray): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val amount = row.getString(2)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(row.getString(0).ifEmpty { "Movimiento" }, 15f, Pulso.TEXT, Weight.SEMIBOLD))
            addView(label(row.getString(1), 11f, Pulso.MUTED, Weight.MONO).pad(top = 4))
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            addView(label(amount, 19f, if (amount.startsWith("-")) Pulso.NEON else Pulso.CYAN, Weight.BOLD))
            addView(label(row.getString(3), 11f, Pulso.MUTED, Weight.MONO).pad(top = 4))
        })
    }

    /** `[label, value]` on one line, the value right-aligned. */
    private fun pairRow(row: JSONArray): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(label(row.getString(0), 14f, Pulso.TEXT),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(label(row.getString(1), 13f, Pulso.CYAN, Weight.MONO))
    }

    /** `[label, value]`, label above. Long hexadecimal values are set in the fixed-width face. */
    private fun fieldRow(row: JSONArray): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val value = row.getString(1)
        val hex = value.length >= 8 && value.all { it.isDigit() || it in 'A'..'F' || it == ' ' }
        addView(label(row.getString(0).uppercase(), 10f, Pulso.MUTED, Weight.SEMIBOLD, 0.16f))
        addView(label(value, if (hex) 14f else 16f, Pulso.TEXT, if (hex) Weight.MONO else Weight.REGULAR).apply {
            setTextIsSelectable(true)
        }.pad(top = 5))
    }

    private fun note(text: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(View(context).apply { setBackgroundColor(Pulso.AMBER) },
            LinearLayout.LayoutParams(dp(2), LinearLayout.LayoutParams.MATCH_PARENT))
        addView(label(text, 13f, Pulso.MUTED).apply { setPadding(dp(12), dp(2), 0, dp(2)) })
    }

    private fun showError(message: String, heading: String = "NO SE PUDO ABRIR") {
        onHome = false
        content.removeAllViews()
        content.addView(backLink("RESPALDOS") { showHome() })
        content.addView(label("ERROR", 26f, Pulso.DANGER, Weight.BOLD, 0.1f))
        content.addView(plate(Pulso.DANGER) {
            addView(header(heading, Pulso.DANGER))
            addView(label(message, 15f, Pulso.TEXT).pad(top = 10))
        }, below(16))
        Log.w(TAG, "error shown: $message")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val card = shownCard
        when {
            scan != null -> closeScan()
            onHome -> super.onBackPressed()
            consoleOpen -> showHome()
            optionsOpen -> showHome()
            pinOpen && card != null -> showCard(card)
            // From the receipt, back returns to the card it was made from.
            card != null && content.findViewWithTag<View>(RECEIPT) != null -> showCard(card)
            else -> showHome()
        }
    }

    // --------------------------------------------------------------------------------- options

    private fun showOptions() {
        onHome = false
        optionsOpen = true
        content.removeAllViews()
        content.addView(backLink("INICIO") { showHome() })
        content.addView(label("OPCIONES", 28f, Pulso.NEON, Weight.BOLD, 0.08f))
        content.addView(label("// TEMA · RESPALDOS · EMVY", 11f, Pulso.MUTED, Weight.MONO, 0.08f).pad(top = 6))

        content.addView(plate(Pulso.CYAN) {
            addView(header("TEMA", Pulso.CYAN, Pulso.theme.name.uppercase()))
            for (theme in Themes.ALL) {
                val selected = theme == Pulso.theme
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setPadding(0, dp(10), 0, dp(10))
                    setOnClickListener { selectTheme(theme) }
                }
                val swatch = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(View(this@MainActivity).apply { setBackgroundColor(theme.void) }, LinearLayout.LayoutParams(dp(12), dp(18)))
                    addView(View(this@MainActivity).apply { setBackgroundColor(theme.neon) }, LinearLayout.LayoutParams(dp(12), dp(18)))
                    addView(View(this@MainActivity).apply { setBackgroundColor(theme.cyan) }, LinearLayout.LayoutParams(dp(12), dp(18)))
                    background = CutPlate(resources.displayMetrics.density, theme.void, Pulso.LINE)
                }
                row.addView(swatch)
                row.addView(label(theme.name, 14f, if (selected) Pulso.NEON else Pulso.TEXT,
                    if (selected) Weight.BOLD else Weight.REGULAR).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
                })
                if (selected) row.addView(label("●", 12f, Pulso.NEON))
                addView(row, below(2))
                if (theme != Themes.ALL.last()) addView(hairline())
            }
            addView(label("El tema se guarda en la app y se aplica a todas las pantallas.", 11f, Pulso.MUTED).pad(top = 8))
        }, below(14))

        val dictOn = prefs.getBoolean(KEY_DICT, false)
        content.addView(plate(Pulso.CYAN) {
            addView(header("MIFARE CLASSIC · DICCIONARIO", Pulso.CYAN, if (dictOn) "ON" else "OFF"))
            addView(label("Encendido: al leer una MIFARE Classic se prueban las 2.509 llaves conocidas (Flipper + Proxmark3) en los 16 sectores, Key A y Key B, hasta abrir cada uno. Cada llave fallida tarda ~0,5 s; el barrido completo dura horas. Apagado: sólo las 5 llaves comunes en todos los sectores y ~5 min de diccionario en el primer sector cerrado. Nunca escribe la tarjeta.", 12f, Pulso.MUTED).pad(top = 8))
        }, below(14))

        content.addView(button(if (dictOn) "DICCIONARIO MIFARE: ENCENDIDO" else "DICCIONARIO MIFARE: APAGADO", filled = false) {
            prefs.edit().putBoolean(KEY_DICT, !dictOn).apply()
            showOptions()
        }, below(8))

        val files = backupsDir().listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
        val bytes = files.sumOf { it.length() }
        content.addView(plate(Pulso.CYAN) {
            addView(header("RESPALDOS", Pulso.CYAN, files.size.toString().padStart(2, '0')))
            addView(label("${files.size} archivos · ${bytes / 1024} KB", 16f, Pulso.TEXT, Weight.SEMIBOLD).pad(top = 10))
            addView(label("Carpeta: ${backupsDir().absolutePath}", 11f, Pulso.MUTED, Weight.MONO).apply { setTextIsSelectable(true) }.pad(top = 6))
            addView(label("Para borrar uno: mantenlo pulsado en la lista, o abre la tarjeta y usa BORRAR RESPALDO.", 12f, Pulso.MUTED).pad(top = 8))
        }, below(14))

        content.addView(button("BORRAR TODOS LOS RESPALDOS", filled = false) {
            confirmDeleteAll(files.toList()) { showHome() }
        }, below(12))

        content.addView(plate(Pulso.LINE) {
            addView(header("CARPETA EMVY", Pulso.CYAN))
            addView(label(EmvyExport.projectDir(this@MainActivity).absolutePath, 12f, Pulso.TEXT, Weight.MONO).apply { setTextIsSelectable(true) }.pad(top = 8))
            addView(label("Lo capturado se escribe aquí con el formato de proyecto de EMVy Controller (project.json, captures/, sessions/). Pásala con adb pull o desde el gestor de archivos.", 12f, Pulso.MUTED).pad(top = 6))
        }, below(14))

        val version = packageManager.getPackageInfo(packageName, 0).versionName
        content.addView(label("v$version · núcleo knowNFC", 10f, Pulso.FAINT, Weight.MONO, 0.08f).apply {
            gravity = Gravity.END
        }.pad(top = 18))
    }

    /** Applies and stores the picked theme, then redraws Options in the new palette. */
    private fun selectTheme(theme: Theme) {
        prefs.edit().putString(KEY_THEME, theme.id).apply()
        Pulso.use(theme)
        window.statusBarColor = Pulso.VOID
        window.navigationBarColor = Pulso.VOID
        root.invalidate()
        Log.i(TAG, "theme selected: ${theme.id}")
        showOptions()
    }

    private fun confirmDelete(file: File, title: String, name: String, done: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage("¿Borrar el respaldo $name? No se puede deshacer.")
            .setNegativeButton("CANCELAR", null)
            .setPositiveButton("BORRAR") { _, _ ->
                val ok = runCatching { file.delete() }.getOrDefault(false)
                Log.i(TAG, "delete backup: ok=$ok")
                done()
            }
            .show()
    }

    private fun confirmDeleteAll(files: List<File>, done: () -> Unit) {
        if (files.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("BORRAR TODOS LOS RESPALDOS")
            .setMessage("¿Borrar ${files.size} respaldos? No se puede deshacer.")
            .setNegativeButton("CANCELAR", null)
            .setPositiveButton("BORRAR TODOS") { _, _ ->
                var deleted = 0
                for (f in files) if (runCatching { f.delete() }.getOrDefault(false)) deleted++
                Log.i(TAG, "delete all backups: $deleted/${files.size}")
                done()
            }
            .show()
    }

    private fun showEmvyResult(report: String, back: () -> Unit) {
        onHome = false
        content.removeAllViews()
        content.addView(backLink("VOLVER") { back() })
        content.addView(label("EMVY", 28f, Pulso.NEON, Weight.BOLD, 0.1f))
        content.addView(label("// EXPORTACIÓN", 11f, Pulso.MUTED, Weight.MONO, 0.08f).pad(top = 6))
        content.addView(plate(Pulso.CYAN) {
            addView(header("ARCHIVOS ESCRITOS", Pulso.CYAN))
            addView(label(report.ifEmpty { "No había nada que exportar." }, 13f, Pulso.TEXT, Weight.MONO).apply { setTextIsSelectable(true) }.pad(top = 10))
            addView(label("Abre esa carpeta en EMVy Controller (o pásala con adb pull) para ver la captura y la sesión.", 12f, Pulso.MUTED).pad(top = 8))
        }, below(16))
    }

    // --------------------------------------------------------------------------------- apdu console

    private fun showApduConsole() {
        onHome = false
        consoleOpen = true
        samOpen = false
        content.removeAllViews()
        content.addView(backLink("INICIO") { showHome() })
        content.addView(label("CONSOLA APDU", 28f, Pulso.NEON, Weight.BOLD, 0.08f))
        content.addView(label("// APDUS CRUDOS · CHIP O NFC", 11f, Pulso.MUTED, Weight.MONO, 0.08f).pad(top = 6))

        val status = label("", 11f, Pulso.CYAN, Weight.MONO)
        val result = label("Sin envíos todavía.", 12f, Pulso.MUTED, Weight.MONO).apply { setTextIsSelectable(true) }

        val targetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun targetKey(target: Reader.Target, text: String) = label(text, 13f,
            if (apduTarget == target) Pulso.VOID else Pulso.CYAN, Weight.BOLD, 0.08f).apply {
            background = CutPlate(resources.displayMetrics.density,
                if (apduTarget == target) Pulso.NEON else Pulso.PANEL,
                if (apduTarget == target) Pulso.NEON else Pulso.CYAN)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            isClickable = true
            setOnClickListener { apduTarget = target; showApduConsole() }
        }
        targetRow.addView(targetKey(Reader.Target.CHIP, "CHIP"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        targetRow.addView(targetKey(Reader.Target.NFC, "NFC"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(targetRow, below(14))

        // SAM/PSAM sockets: the same console, targeted at slot 1..4 (raw administration, no card gate).
        val samTargets = listOf(Reader.Target.SAM1, Reader.Target.SAM2, Reader.Target.SAM3, Reader.Target.SAM4)
        val samRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((i, t) in samTargets.withIndex()) {
            samRow.addView(targetKey(t, "SAM ${t.samSlot}"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i < samTargets.size - 1) marginEnd = dp(8)
            })
        }
        content.addView(samRow, below(8))

        val input = EditText(this).apply {
            setTextColor(Pulso.TEXT)
            setHintTextColor(Pulso.FAINT)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            hint = "00 A4 04 00 0E 32 50 41 59 2E 53 59 53 2E 44 44 46 30 31 00"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = CutPlate(resources.displayMetrics.density, Pulso.PANEL, Pulso.LINE)
            minLines = 2
        }
        input.setText(consoleDraft)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { consoleDraft = s?.toString() ?: "" }
        })
        content.addView(input, below(10))

        // ---- common APDU quick picks (horizontal strip)
        val presetScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((name, hex) in ApduPresets.COMMON) {
            presetRow.addView(label(name, 11f, Pulso.CYAN, Weight.MONO, 0.06f).apply {
                background = CutPlate(resources.displayMetrics.density, Pulso.PANEL, Pulso.LINE)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                isClickable = true
                setOnClickListener { input.setText(hex) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
        presetScroll.addView(presetRow)
        content.addView(presetScroll, below(8))

        fun applyRaw(raw: Reader.Raw) {
            if (!consoleOpen) return
            if (raw.problem != null) {
                status.setTextColor(Pulso.AMBER)
                status.text = raw.problem
                return
            }
            consoleTranscript = raw.exchanges
            consoleAtr = raw.atr
            val sb = StringBuilder()
            raw.uid?.let { sb.append("UID  $it\n") }
            raw.atr?.let { sb.append("ATR  $it\n") }
            if (sb.isNotEmpty()) sb.append("\n")
            for (ex in raw.exchanges) {
                sb.append("> ${ex.command.joinToString("") { "%02X".format(it) }}\n")
                val rsp = ex.response
                if (rsp == null) {
                    sb.append("< sin respuesta\n")
                } else {
                    val sw = "%02X%02X".format(rsp[rsp.size - 2], rsp[rsp.size - 1])
                    sb.append("< ${rsp.joinToString(" ") { "%02X".format(it) }}   [$sw]\n")
                }
            }
            status.setTextColor(Pulso.CYAN)
            status.text = "${raw.exchanges.size} intercambio(s)"
            result.setTextColor(Pulso.TEXT)
            result.text = sb.toString()
        }

        // ---- mutations: field sweeps + random perturbations of the command in the box
        content.addView(plate(Pulso.LINE) {
            addView(header("MUTACIONES", Pulso.CYAN, if (consoleMutations.isEmpty()) "" else consoleMutations.size.toString().padStart(2, '0')))
            addView(label("Genera variantes de la APDU del campo: barre CLA, INS, P1, P2 y Le, más 12 al azar. Lo que la app bloquea (PIN, GENERATE AC) no se genera.", 12f, Pulso.MUTED).pad(top = 8))
            addView(button("GENERAR MUTACIONES", filled = false) {
                if (apduTarget.samSlot != null) {
                    status.setTextColor(Pulso.AMBER)
                    status.text = "Las mutaciones son para tarjetas: elige CHIP o NFC (no SAM)."
                    return@button
                }
                val token = input.text.toString().split(Regex("\\s+")).firstOrNull { it.isNotEmpty() }
                val base = token?.let { t ->
                    val clean = t.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                    if (clean.length < 8 || clean.length % 2 != 0) null
                    else ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                }
                if (base == null) {
                    status.setTextColor(Pulso.DANGER)
                    status.text = "Escribe o elige una APDU base válida (hex, 4 bytes o más)."
                    return@button
                }
                consoleMutations = try { ApduMutations.generate(base) } catch (e: Exception) { emptyList() }
                consoleMutationNote = if (consoleMutations.isEmpty()) "No salió ninguna mutación permitida."
                    else "Toca una para cargarla en el campo, o manda todas."
                Log.i(TAG, "mutations: base=${base.size}B generated=${consoleMutations.size}")
                showApduConsole()
            }, below(10))
            if (consoleMutationNote.isNotEmpty()) addView(label(consoleMutationNote, 11f, Pulso.CYAN, Weight.MONO).pad(top = 8))
            for ((i, m) in consoleMutations.withIndex()) {
                val h = m.joinToString("") { "%02X".format(it) }
                addView(label("${(i + 1).toString().padStart(2, '0')}  $h", 11f, Pulso.TEXT, Weight.MONO).apply {
                    isClickable = true
                    setOnClickListener { input.setText(h); consoleDraft = h }
                }.pad(top = 6))
            }
        }, below(12))

        if (consoleMutations.isNotEmpty()) {
            content.addView(button("ENVIAR TODAS (${consoleMutations.size})", filled = true) {
                if (apduTarget.samSlot != null) {
                    status.setTextColor(Pulso.AMBER)
                    status.text = "Las mutaciones son para tarjetas: elige CHIP o NFC (no SAM)."
                    return@button
                }
                val batch = consoleMutations
                status.setTextColor(Pulso.CYAN)
                status.text = "ENVIANDO ${batch.size}…"
                val target = apduTarget
                thread(name = "apdu-batch") {
                    val raw = try {
                        Reader.raw(target, batch, waitMs = 8_000)
                    } catch (e: Throwable) {
                        Reader.Raw(null, null, emptyList(), "La consola falló: ${e.message}.")
                    }
                    Log.i(TAG, "apdu batch: target=$target apdus=${batch.size} exchanges=${raw.exchanges.size} problem=${raw.problem}")
                    runOnUiThread { applyRaw(raw) }
                }
            }, below(10))
            content.addView(button("LIMPIAR MUTACIONES", filled = false) {
                consoleMutations = emptyList()
                consoleMutationNote = ""
                showApduConsole()
            }, below(10))
        }

        content.addView(button("ENVIAR", filled = true) {
            val tokens = input.text.toString().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val parsed = ArrayList<ByteArray>()
            var bad: String? = null
            for (token in tokens) {
                val clean = token.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
                if (clean.length < 8 || clean.length % 2 != 0) { bad = token; break }
                parsed.add(ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() })
            }
            if (bad != null) {
                status.setTextColor(Pulso.DANGER)
                status.text = "APDU inválido: $bad (hex, al menos 4 bytes)"
                return@button
            }
            if (parsed.isEmpty()) {
                status.setTextColor(Pulso.DANGER)
                status.text = "Escribe al menos un APDU hex."
                return@button
            }
            status.setTextColor(Pulso.CYAN)
            status.text = "ENVIANDO…"
            val target = apduTarget
            thread(name = "apdu-console") {
                val raw = try {
                    Reader.raw(target, parsed, waitMs = 8_000)
                } catch (e: Throwable) {
                    Reader.Raw(null, null, emptyList(), "La consola falló: ${e.message}.")
                }
                Log.i(TAG, "apdu console: target=$target apdus=${parsed.size} exchanges=${raw.exchanges.size} problem=${raw.problem}")
                runOnUiThread { applyRaw(raw) }
            }
        }, below(12))
        content.addView(status, below(6))
        content.addView(plate(Pulso.LINE) {
            addView(header("RESPUESTA", Pulso.CYAN))
            addView(result.pad(top = 8))
        }, below(10))
        content.addView(button("EXPORTAR SESIÓN A EMVY", filled = false) {
            if (consoleTranscript.isEmpty()) {
                status.setTextColor(Pulso.AMBER)
                status.text = "No hay intercambios que exportar."
                return@button
            }
            val report = try {
                EmvyExport.exportSession(this, consoleTranscript, consoleAtr)
            } catch (e: Exception) {
                "Error: ${e.message}"
            }
            showEmvyResult(report) { showApduConsole() }
        }, below(10))
        content.addView(note("Los APDUs van tal cual a la tarjeta. La app sigue bloqueando comandos de PIN (VERIFY/CHANGE) y de pago (GENERATE AC). En los destinos SAM 1..4 ese bloqueo NO se aplica: las APDUs van crudas a la SAM (administración) y una escritura puede cambiar sus claves o su estado."), below(10))
    }

    /** SAM/PSAM sockets 1..4: probe (SELECT_SLOT + DETECT + OPEN) and show the status of each. */
    private fun showSam() {
        onHome = false
        samOpen = true
        consoleOpen = false
        optionsOpen = false
        content.removeAllViews()
        content.addView(backLink("INICIO") { showHome() })
        content.addView(label("SAM / PSAM", 28f, Pulso.NEON, Weight.BOLD, 0.08f))
        content.addView(label("// SOCKETS SAM 1..4 · DETECTAR Y ABRIR (ATR)", 11f, Pulso.MUTED, Weight.MONO, 0.08f).pad(top = 6))
        content.addView(button("PROBAR SAM 1..4", filled = true) {
            thread(name = "sam-probe") {
                val text = try {
                    Reader.samProbe().joinToString("\n") { s -> "slot ${s.slot}: ${s.note}" }
                } catch (e: Throwable) {
                    "La prueba falló: ${e.message ?: e.javaClass.simpleName}."
                }
                Log.i(TAG, "sam probe: " + text.replace("\n", " | "))
                runOnUiThread {
                    samLast = text
                    if (samOpen) showSam()
                }
            }
        }, below(14))
        content.addView(plate(Pulso.LINE) {
            addView(header("SALIDA", Pulso.CYAN))
            addView(label(if (samLast.isEmpty()) "Sin probar todavía." else samLast, 12f, Pulso.TEXT, Weight.MONO).apply { setTextIsSelectable(true) }.pad(top = 8))
        }, below(12))
        content.addView(button("CONSOLA APDU → SAM", filled = false) {
            apduTarget = Reader.Target.SAM1
            consoleDraft = ""
            showApduConsole()
        }, below(10))
        content.addView(note("Probar solo detecta y, si la SAM abre, lee su ATR: no envía APDUs. Para hablar con la SAM elige SAM 1..4 en la CONSOLA APDU: esas APDUs van crudas (sin el bloqueo de tarjetas), y una escritura puede cambiar claves o estado de la SAM. En esta unidad los slots 1 y 2 detectan tarjeta pero ICC_OPEN devuelve 0xF7C4."), below(10))
    }

    // --------------------------------------------------------------------------------- pieces

    private fun backLink(where: String, go: () -> Unit) = label("‹ $where", 12f, Pulso.CYAN, Weight.MONO, 0.1f).apply {
        setPadding(0, dp(4), dp(24), dp(18))
        setOnClickListener { go() }
    }

    /** A cut-corner button: filled in neon for the main action, outlined in cyan otherwise. */
    private fun button(title: String, filled: Boolean, action: () -> Unit) =
        label(title, 15f, if (filled) Pulso.VOID else Pulso.CYAN, Weight.BOLD, 0.14f).apply {
            background = if (filled) CutPlate(resources.displayMetrics.density, Pulso.NEON, Pulso.NEON, cut = 12f)
            else CutPlate(resources.displayMetrics.density, Pulso.PANEL, Pulso.CYAN, cut = 12f)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(16))
            isClickable = true
            setOnClickListener { action() }
        }

    /** `// TITLE ─────── 03`: a section heading with a rule and an optional count. */
    private fun header(title: String, color: Int, count: String? = null): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(label("// $title", 11f, color, Weight.MONO, 0.14f))
        addView(View(context).apply { setBackgroundColor(Pulso.LINE) },
            LinearLayout.LayoutParams(0, dp(1), 1f).apply { marginStart = dp(10); marginEnd = if (count != null) dp(10) else 0 })
        if (count != null) addView(label(count, 11f, Pulso.MUTED, Weight.MONO))
    }

    private fun plate(accent: Int?, edge: Int = accent ?: Pulso.LINE, fill: Int = Pulso.PANEL, build: LinearLayout.() -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = CutPlate(resources.displayMetrics.density, fill, edge, accent)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            build()
        }

    private fun hairline() = View(this).apply {
        setBackgroundColor(Pulso.LINE_DIM)
        minimumHeight = dp(1)
    }

    private fun label(value: String, size: Float, color: Int, weight: Weight = Weight.REGULAR, spacing: Float = 0f) =
        Pulso.text(this, value, size, color, weight, spacing)

    private fun TextView.pad(top: Int) = apply { setPadding(paddingLeft, dp(top), paddingRight, paddingBottom) }

    private fun below(space: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(space) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "knownfc"
        const val KEY_THEME = "theme"
        const val KEY_DICT = "mifare_dictionary"
        const val PICK_FILE = 1
        const val RECEIPT = "receipt"
        const val SCAN_CANCEL = "scan-cancel"
        /** Debug aid: `am start -n cc.iwakura.knownfc/.MainActivity --es open <path>`. */
        const val EXTRA_OPEN = "open"
        /** Debug aid: with `--ez receipt true`, go straight to the receipt of the opened backup. */
        const val EXTRA_RECEIPT = "receipt"
        /** Debug aid: with `--ez scan true`, open the scan view. */
        const val EXTRA_SCAN = "scan"
        /** Debug aid: with `--ez swipe true`, open the magnetic stripe view. */
        const val EXTRA_SWIPE = "swipe"
        /** Debug aid: with `--ez selftest true`, read a made-up chip through the core (no reader). */
        const val EXTRA_SELFTEST = "selftest"
        /** Debug aid: with `--ez pinscreen true`, open the NIP pad (sends nothing until OK). */
        const val EXTRA_PIN = "pinscreen"
    }
}
