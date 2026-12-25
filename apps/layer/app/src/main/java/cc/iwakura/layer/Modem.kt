package cc.iwakura.layer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.SystemClock
import android.provider.Settings
import android.telephony.AccessNetworkConstants
import android.telephony.CellInfo
import android.telephony.CellInfoLte
import android.telephony.NetworkScan
import android.telephony.NetworkScanRequest
import android.telephony.RadioAccessSpecifier
import android.telephony.TelephonyManager
import android.telephony.TelephonyScanManager
import android.util.Log
import java.util.concurrent.Executor

/**
 * The terminal's own modem through Android's public telephony API. Two things: the cells the
 * modem already sees (any app with the location permission), and a search for other networks
 * (only an app the system image installs as privileged).
 *
 * Cell identifiers reveal where the device is: nothing here logs a PCI, channel, TAC or cell id.
 */
class Modem(private val context: Context) {
    private val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    private val location = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    /** Why the modem cannot be asked, in the order the user has to fix things; null when it can. */
    enum class Problem { NO_RADIO, NO_PERMISSION, LOCATION_OFF, AIRPLANE_MODE, NO_SIM }

    val hasLocationPermission: Boolean
        get() = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** True when the system image granted the permission a search for other networks needs. */
    val canSearch: Boolean
        get() = context.checkSelfPermission(Manifest.permission.MODIFY_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    fun problem(): Problem? = when {
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) -> Problem.NO_RADIO
        !hasLocationPermission -> Problem.NO_PERMISSION
        !location.isLocationEnabled -> Problem.LOCATION_OFF
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0 -> Problem.AIRPLANE_MODE
        telephony.simState == TelephonyManager.SIM_STATE_ABSENT -> Problem.NO_SIM
        else -> null
    }

    /** What one refresh gave: the LTE cells, and how many cells of other technologies were left out. */
    class Snapshot(val cells: List<Cell>, val otherTechnologies: Int, val failure: String?)

    /**
     * Asks the modem for a fresh list. Android limits how often it really asks the radio; each
     * cell carries its own age, so a reused answer shows as old.
     */
    fun refresh(executor: Executor, done: (Snapshot) -> Unit) {
        try {
            telephony.requestCellInfoUpdate(executor, object : TelephonyManager.CellInfoCallback() {
                override fun onCellInfo(cells: MutableList<CellInfo>) = done(snapshot(cells, null))
                override fun onError(code: Int, detail: Throwable?) {
                    Log.w(TAG, "cell info error code=$code")
                    done(Snapshot(emptyList(), 0, "El módem no entregó la lista de celdas (código $code)."))
                }
            })
        } catch (e: SecurityException) {
            done(Snapshot(emptyList(), 0, "Android negó la lista de celdas: falta el permiso de ubicación."))
        } catch (e: RuntimeException) {
            Log.w(TAG, "cell info request failed: ${e.javaClass.simpleName}")
            done(Snapshot(emptyList(), 0, "No se pudo pedir la lista de celdas (${e.javaClass.simpleName})."))
        }
    }

    private fun snapshot(infos: List<CellInfo>, failure: String?): Snapshot {
        val now = SystemClock.elapsedRealtime()
        val cells = infos.mapNotNull { cell(it, now) }
        Log.i(TAG, "cell info: lte=${cells.size} other=${infos.size - cells.size}")
        return Snapshot(cells, infos.count { it !is CellInfoLte }, failure)
    }

    private fun cell(info: CellInfo, now: Long): Cell? {
        if (info !is CellInfoLte) return null
        val id = info.cellIdentity
        val signal = info.cellSignalStrength
        return Cells.fromRaw(
            pci = id.pci, earfcn = id.earfcn, tac = id.tac, ci = id.ci,
            mcc = id.mccString, mnc = id.mncString, bands = id.bands, bandwidthKhz = id.bandwidth,
            rsrp = signal.rsrp, rsrq = signal.rsrq, rssnr = signal.rssnr,
            registered = info.isRegistered, ageMs = now - info.timestampMillis,
        )
    }

    /** A running search for other networks. */
    class Search internal constructor(private val scan: NetworkScan?) {
        fun stop() {
            try { scan?.stopScan() } catch (e: RuntimeException) { Log.w(TAG, "stop scan: ${e.javaClass.simpleName}") }
        }
    }

    /**
     * Searches every LTE band for cells of any operator, reporting them as they come. The modem
     * leaves its own network to listen, so mobile data may stop while this runs. [finished] gets
     * null for a complete search, or a sentence saying why it ended.
     *
     * Returns null, after calling [finished], when the search could not even start.
     */
    fun search(executor: Executor, found: (List<Cell>) -> Unit, finished: (String?) -> Unit): Search? {
        if (!canSearch) {
            finished(NEEDS_PRIVILEGE)
            return null
        }
        val request = NetworkScanRequest(
            NetworkScanRequest.SCAN_TYPE_ONE_SHOT,
            arrayOf(RadioAccessSpecifier(AccessNetworkConstants.AccessNetworkType.EUTRAN, null, null)),
            /* searchPeriodicity, unused for one shot */ 5,
            MAX_SEARCH_SECONDS,
            /* incrementalResults */ true,
            /* incrementalResultsPeriodicity, seconds */ 3,
            /* plmns: any */ null,
        )
        val callback = object : TelephonyScanManager.NetworkScanCallback() {
            override fun onResults(results: MutableList<CellInfo>) {
                val now = SystemClock.elapsedRealtime()
                val cells = results.mapNotNull { cell(it, now) }
                Log.i(TAG, "search results: lte=${cells.size} other=${results.size - cells.size}")
                if (cells.isNotEmpty()) found(cells)
            }
            override fun onComplete() { Log.i(TAG, "search complete"); finished(null) }
            override fun onError(error: Int) { Log.w(TAG, "search error $error"); finished(searchError(error)) }
        }
        return try {
            Search(telephony.requestNetworkScan(request, executor, callback)).also {
                Log.i(TAG, "search started")
            }
        } catch (e: SecurityException) {
            finished(NEEDS_PRIVILEGE)
            null
        } catch (e: RuntimeException) {
            // UnsupportedOperationException without the radio-access feature, or a modem that refuses.
            Log.w(TAG, "search failed to start: ${e.javaClass.simpleName}")
            finished("Este módem no aceptó la búsqueda (${e.javaClass.simpleName}).")
            null
        }
    }

    companion object {
        const val TAG = "layer"
        const val MAX_SEARCH_SECONDS = 180

        const val NEEDS_PRIVILEGE =
            "Buscar otras redes exige un permiso que Android solo da a las apps del sistema " +
                "(MODIFY_PHONE_STATE). Layer está instalada como app normal: puede mostrar las celdas " +
                "de tu red, pero no buscar las de otras. Hace falta que la imagen del aparato la instale con privilegios."

        fun searchError(code: Int): String = when (code) {
            NetworkScan.ERROR_MODEM_ERROR -> "El módem falló durante la búsqueda. Intenta de nuevo."
            NetworkScan.ERROR_INVALID_SCAN -> "El módem rechazó la petición de búsqueda."
            NetworkScan.ERROR_MODEM_UNAVAILABLE -> "El módem está ocupado. Espera unos segundos y vuelve a buscar."
            NetworkScan.ERROR_UNSUPPORTED -> "Este módem no sabe buscar otras redes de esta forma."
            NetworkScan.ERROR_INTERRUPTED -> "Algo interrumpió la búsqueda (otra búsqueda o un cambio de red). Vuelve a intentar."
            else -> "La búsqueda terminó con un error ($code)."
        }
    }
}
