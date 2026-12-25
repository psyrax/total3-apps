package cc.iwakura.layer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Three views over the terminal's modem: the list of LTE cells it sees, one cell followed live,
 * and a search for other networks. Started with `--ez selftest true` it shows made-up cells and
 * never asks the modem, so its screens can be captured without revealing where the device is.
 */
class MainActivity : Activity() {
    private enum class View3 { LIST, LIVE, SEARCH }

    private lateinit var modem: Modem
    private lateinit var content: LinearLayout
    private val handler = Handler(Looper.getMainLooper())

    private var view = View3.LIST
    private var selfTest = false
    private var started = false

    private var cells: List<Cell> = emptyList()
    private var otherTechnologies = 0
    private var failure: String? = null
    private var refreshes = 0
    private var askedPermission = false

    private var followed: String? = null
    private val history = History()

    private var search: Modem.Search? = null
    private var searching = false
    private var searchStartedAt = 0L
    private var searchFound: List<Cell> = emptyList()
    private var searchNote: String? = null

    private val tick = object : Runnable {
        override fun run() {
            if (!started) return
            refresh()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        modem = Modem(this)
        selfTest = intent?.getBooleanExtra(EXTRA_SELFTEST, false) == true
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(BACKGROUND)
            addView(content)
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                content.setPadding(dp(20), bars.top + dp(16), dp(20), bars.bottom + dp(32))
                insets
            }
        })
        Log.i(Modem.TAG, "start selftest=$selfTest canSearch=${modem.canSearch}")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        selfTest = intent.getBooleanExtra(EXTRA_SELFTEST, false)
        view = View3.LIST
        draw()
    }

    override fun onStart() {
        super.onStart()
        started = true
        handler.post(tick)
        draw()
    }

    override fun onStop() {
        started = false
        handler.removeCallbacks(tick)
        // A search keeps the modem off its network: never leave one running in the background.
        stopSearch("La búsqueda se detuvo al salir de Layer.")
        super.onStop()
    }

    @Deprecated("Plain Activity: the framework still routes the system back gesture here.")
    override fun onBackPressed() {
        if (view == View3.LIST) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        } else {
            if (view == View3.SEARCH) stopSearch(null)
            view = View3.LIST
            draw()
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        refresh()
    }

    // ------------------------------------------------------------------------------ data

    private fun refresh() {
        if (selfTest) {
            accept(Modem.Snapshot(SelfTest.cells(refreshes), 1, null))
            return
        }
        if (modem.problem() != null) {
            cells = emptyList()
            draw()
            return
        }
        // While a search runs the modem is away from its network: do not ask it for anything else.
        if (searching) return
        modem.refresh(mainExecutor, ::accept)
    }

    private fun accept(snapshot: Modem.Snapshot) {
        refreshes++
        cells = Cells.sorted(snapshot.cells)
        otherTechnologies = snapshot.otherTechnologies
        failure = snapshot.failure
        followed?.let { key ->
            history.add(SystemClock.elapsedRealtime(), cells.firstOrNull { it.key == key }?.rsrpDbm)
        }
        if (view != View3.SEARCH) draw()
    }

    private fun startSearch() {
        searchFound = emptyList()
        searchNote = null
        if (selfTest) {
            searchFound = SelfTest.otherNetworks()
            searchNote = "Autoprueba: resultados inventados, no se usó el módem."
            draw()
            return
        }
        searching = true
        searchStartedAt = SystemClock.elapsedRealtime()
        search = modem.search(
            mainExecutor,
            found = { batch -> searchFound = Cells.sorted(Cells.merge(searchFound, batch)); if (view == View3.SEARCH) draw() },
            finished = { problem ->
                searching = false
                search = null
                searchNote = problem ?: if (searchFound.isEmpty()) "Búsqueda completa: sin celdas en esta pasada." else "Búsqueda completa."
                if (view == View3.SEARCH) draw()
            },
        )
        draw()
    }

    private fun stopSearch(note: String?) {
        if (!searching) return
        search?.stop()
        search = null
        searching = false
        searchNote = note ?: "Búsqueda detenida. Se conserva lo encontrado."
    }

    // ------------------------------------------------------------------------------ views

    private fun draw() {
        content.removeAllViews()
        when (view) {
            View3.LIST -> drawList()
            View3.LIVE -> drawLive()
            View3.SEARCH -> drawSearch()
        }
    }

    private fun drawList() {
        line("LAYER", 28f, ACCENT, bold = true)
        line(if (selfTest) "AUTOPRUEBA · CELDAS INVENTADAS" else "CELDAS LTE QUE VE EL MÓDEM", 13f, DIM)

        val problem = if (selfTest) null else modem.problem()
        if (problem != null) {
            drawProblem(problem)
            return
        }
        failure?.let { line(it, 14f, WARNING) }
        if (cells.isEmpty()) {
            line(if (refreshes == 0) "Preguntando al módem…" else "Sin celdas LTE en esta pasada.", 16f, TEXT)
            if (refreshes > 0) line("No significa que no haya cobertura: una celda débil puede faltar en una lectura.", 13f, DIM)
        }
        for (cell in cells) content.addView(row(cell) {
            followed = cell.key
            history.clear()
            view = View3.LIVE
            draw()
        })
        if (otherTechnologies > 0) {
            line("$otherTechnologies celda(s) de otra tecnología (no LTE) no se muestran.", 13f, DIM)
        }
        if (cells.isNotEmpty()) {
            line("Las celdas vecinas suelen venir sin operador: el módem solo lo conoce de la que usa.", 12f, DIM)
        }
        button("BUSCAR OTRAS REDES") { view = View3.SEARCH; draw() }
    }

    private fun drawProblem(problem: Modem.Problem) {
        when (problem) {
            Modem.Problem.NO_RADIO -> line("Este aparato no tiene radio celular.", 16f, WARNING)
            Modem.Problem.NO_PERMISSION -> {
                line("Android solo entrega la lista de celdas a una app con permiso de ubicación precisa, " +
                    "porque las celdas dicen dónde estás. Layer no guarda ni envía nada.", 15f, TEXT)
                button("DAR PERMISO") {
                    if (!askedPermission || shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
                        askedPermission = true
                        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
                    } else {
                        // Denied for good: Android no longer shows the dialog.
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:$packageName")))
                    }
                }
            }
            Modem.Problem.LOCATION_OFF -> {
                line("La ubicación del sistema está apagada. Con ella apagada Android devuelve una lista vacía.", 15f, TEXT)
                button("ABRIR AJUSTES DE UBICACIÓN") { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
            }
            Modem.Problem.AIRPLANE_MODE -> line("El modo avión está encendido: el módem está apagado. Apágalo y vuelve.", 15f, WARNING)
            Modem.Problem.NO_SIM -> line("No hay SIM. Sin SIM este módem no reporta celdas a las apps.", 15f, WARNING)
        }
    }

    private fun drawLive() {
        val key = followed
        val cell = cells.firstOrNull { it.key == key }
        link("‹ CELDAS") { view = View3.LIST; draw() }
        line("EN VIVO", 13f, DIM)
        if (cell == null) {
            line("—", 72f, DIM, bold = true)
            line("La celda no apareció en la última lectura.", 15f, WARNING)
        } else {
            line(cell.rsrpDbm?.toString() ?: "—", 72f, color(cell.rsrpDbm), bold = true)
            line("dBm (RSRP) · ${Cells.quality(cell.rsrpDbm)} · ${Cells.age(cell.ageMs)}", 14f, DIM)
            content.addView(Bar(this, Cells.fraction(cell.rsrpDbm), color(cell.rsrpDbm)), spaced(dp(14), dp(12)))
        }
        content.addView(Graph(this, history.points(), SystemClock.elapsedRealtime()), spaced(dp(120), dp(16)))
        val seen = history.seenPercent()
        line("Últimos 60 s" + (seen?.let { " · vista en el $it % de las lecturas" } ?: ""), 12f, DIM)
        if (cell != null) {
            pair("Operador", Cells.operator(cell.plmn))
            pair("Banda", cell.band?.let { "B$it" } ?: "—")
            pair("Frecuencia", cell.mhz?.let { "%.1f MHz".format(it) } ?: "—")
            pair("Canal (EARFCN)", cell.earfcn?.toString() ?: "—")
            pair("Ancho", cell.widthMhz?.let { "%.1f MHz".format(it) } ?: "—")
            pair("PCI", cell.pci.toString())
            pair("RSRQ", cell.rsrqDb?.let { "$it dB" } ?: "—")
            pair("SNR", cell.snrDb?.let { "$it dB" } ?: "—")
            pair("TAC", cell.tac?.toString() ?: "—")
            pair("Celda", cell.cellId?.toString() ?: "—")
            if (cell.serving) line("Es la celda que el módem está usando.", 13f, ACCENT)
        }
    }

    private fun drawSearch() {
        link("‹ CELDAS") { stopSearch(null); view = View3.LIST; draw() }
        line("OTRAS REDES", 28f, ACCENT, bold = true)
        if (!selfTest && !modem.canSearch) {
            line(Modem.NEEDS_PRIVILEGE, 15f, WARNING)
            return
        }
        if (searching) {
            val seconds = (SystemClock.elapsedRealtime() - searchStartedAt) / 1000
            line("BUSCANDO… $seconds s de ${Modem.MAX_SEARCH_SECONDS} como máximo · ${searchFound.size} celda(s)", 14f, ACCENT)
            line("Los datos móviles pueden cortarse mientras dura.", 13f, DIM)
            button("DETENER") { stopSearch(null); draw() }
            handler.postDelayed({ if (searching && view == View3.SEARCH) draw() }, 1000)
        } else {
            line("El módem deja su red para escuchar a las demás: los datos móviles pueden cortarse hasta " +
                "${Modem.MAX_SEARCH_SECONDS / 60} minutos. No se conecta a ninguna otra red.", 14f, TEXT)
            button("BUSCAR") {
                if (selfTest) startSearch() else AlertDialog.Builder(this)
                    .setMessage("¿Buscar otras redes? Los datos móviles pueden cortarse mientras dura.")
                    .setPositiveButton("Buscar") { _, _ -> startSearch() }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
        }
        searchNote?.let { line(it, 14f, if (it.startsWith("Búsqueda completa") || it.startsWith("Autoprueba")) ACCENT else WARNING) }
        for (cell in searchFound) content.addView(row(cell, null))
    }

    // ------------------------------------------------------------------------------ pieces

    private fun row(cell: Cell, onClick: (() -> Unit)?): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(if (cell.serving) PANEL_ON else PANEL)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            if (onClick != null) setOnClickListener { onClick() }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(text(Cells.operator(cell.plmn) + if (cell.serving) "  ● EN USO" else "", 15f, if (cell.serving) ACCENT else TEXT, true),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(text(cell.rsrpDbm?.let { "$it dBm" } ?: "— dBm", 17f, color(cell.rsrpDbm), true))
        box.addView(top)
        val where = listOfNotNull(
            cell.band?.let { "B$it" },
            cell.mhz?.let { "%.1f MHz".format(it) },
            "PCI ${cell.pci}",
            Cells.age(cell.ageMs),
        ).joinToString(" · ")
        box.addView(text(where, 13f, DIM, false))
        box.addView(Bar(this, Cells.fraction(cell.rsrpDbm), color(cell.rsrpDbm)),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(8) })
        box.layoutParams = spaced(LinearLayout.LayoutParams.WRAP_CONTENT, dp(10))
        return box
    }

    private fun color(rsrp: Int?): Int = when {
        rsrp == null -> DIM
        rsrp >= -105 -> ACCENT
        rsrp >= -115 -> WARNING
        else -> WEAK
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        typeface = Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun line(value: String, size: Float, color: Int, bold: Boolean = false) {
        content.addView(text(value, size, color, bold), spaced(LinearLayout.LayoutParams.WRAP_CONTENT, dp(8)))
    }

    private fun pair(label: String, value: String) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(text(label.uppercase(), 12f, DIM, false), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(text(value, 15f, TEXT, false).apply { gravity = Gravity.END })
        content.addView(row, spaced(LinearLayout.LayoutParams.WRAP_CONTENT, dp(10)))
    }

    private fun link(label: String, onClick: () -> Unit) {
        content.addView(text(label, 14f, ACCENT, false).apply {
            setPadding(0, dp(8), dp(24), dp(8))
            setOnClickListener { onClick() }
        })
    }

    private fun button(label: String, onClick: () -> Unit) {
        content.addView(Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }, spaced(LinearLayout.LayoutParams.WRAP_CONTENT, dp(18)))
    }

    private fun spaced(height: Int, top: Int) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height).apply { topMargin = top }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** A horizontal level bar. */
    private class Bar(context: Context, private val fraction: Float, private val tint: Int) : View(context) {
        private val paint = Paint()
        override fun onDraw(canvas: Canvas) {
            paint.color = TRACK
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            paint.color = tint
            canvas.drawRect(0f, 0f, width * fraction, height.toFloat(), paint)
        }
    }

    /** The last minute of signal: one mark per reading, a gap where the cell was not seen. */
    private class Graph(context: Context, private val points: List<History.Point>, private val nowMs: Long) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            paint.color = PANEL
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            paint.strokeWidth = 4f
            var previous: Pair<Float, Float>? = null
            for (point in points) {
                val x = width * (1f - (nowMs - point.atMs).coerceIn(0, WINDOW_MS) / WINDOW_MS.toFloat())
                val value = point.value
                if (value == null) {
                    paint.color = WEAK
                    canvas.drawLine(x, height - 6f, x, height.toFloat(), paint)
                    previous = null
                    continue
                }
                val y = height * (1f - Cells.fraction(value))
                paint.color = ACCENT
                previous?.let { canvas.drawLine(it.first, it.second, x, y, paint) }
                canvas.drawCircle(x, y, 5f, paint)
                previous = x to y
            }
        }
    }

    companion object {
        const val EXTRA_SELFTEST = "selftest"
        private const val REFRESH_MS = 5_000L
        private const val WINDOW_MS = 60_000L

        private val BACKGROUND = Color.rgb(0x0a, 0x0c, 0x18)
        private val PANEL = Color.rgb(0x14, 0x18, 0x2a)
        private val PANEL_ON = Color.rgb(0x12, 0x26, 0x30)
        private val TRACK = Color.rgb(0x24, 0x2a, 0x40)
        private val TEXT = Color.rgb(0xe6, 0xe8, 0xf0)
        private val DIM = Color.rgb(0x8a, 0x90, 0xa8)
        private val ACCENT = Color.rgb(0x4d, 0xe0, 0xc0)
        private val WARNING = Color.rgb(0xf0, 0xc0, 0x50)
        private val WEAK = Color.rgb(0xf0, 0x70, 0x70)
    }
}
