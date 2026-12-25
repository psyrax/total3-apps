package cc.iwakura.layer

/**
 * One LTE cell as the modem reported it. Only [pci] is always there: a neighbour cell usually
 * comes with its PCI, channel and signal, and nothing that names its operator.
 */
data class Cell(
    val pci: Int,
    /** Operator as "MCC-MNC", e.g. "334-020". */
    val plmn: String? = null,
    val band: Int? = null,
    val earfcn: Int? = null,
    val mhz: Double? = null,
    /** Bandwidth in MHz. */
    val widthMhz: Double? = null,
    val tac: Int? = null,
    val cellId: Long? = null,
    val rsrpDbm: Int? = null,
    val rsrqDb: Int? = null,
    val snrDb: Int? = null,
    /** The cell the modem is camped on. */
    val serving: Boolean = false,
    /** How old the reading was when the app received it. */
    val ageMs: Long = 0,
) {
    /** Identifies the same cell from one refresh to the next. */
    val key: String get() = "${plmn ?: "?"}:${earfcn ?: -1}:$pci"
}

object Cells {
    /** Android reports a field the modem did not give as this value. */
    const val UNAVAILABLE = Int.MAX_VALUE

    /**
     * LTE downlink channel numbering, 3GPP TS 36.101 table 5.7.3-1: band, lowest downlink
     * frequency in MHz, first and last channel number. F = low + 0.1 × (channel − first).
     */
    private class Range(val band: Int, val lowMhz: Double, val first: Int, val last: Int)

    private val RANGES = listOf(
        Range(1, 2110.0, 0, 599), Range(2, 1930.0, 600, 1199), Range(3, 1805.0, 1200, 1949),
        Range(4, 2110.0, 1950, 2399), Range(5, 869.0, 2400, 2649), Range(7, 2620.0, 2750, 3449),
        Range(8, 925.0, 3450, 3799), Range(12, 729.0, 5010, 5179), Range(13, 746.0, 5180, 5279),
        Range(17, 734.0, 5730, 5849), Range(20, 791.0, 6150, 6449), Range(25, 1930.0, 8040, 8689),
        Range(26, 859.0, 8690, 9039), Range(28, 758.0, 9210, 9659), Range(38, 2570.0, 37750, 38249),
        Range(40, 2300.0, 38650, 39649), Range(41, 2496.0, 39650, 41589),
        Range(66, 2110.0, 66436, 67335), Range(71, 617.0, 68586, 68935),
    )

    private fun range(earfcn: Int) = RANGES.firstOrNull { earfcn in it.first..it.last }

    /** The band a downlink channel belongs to, or null for a channel outside the table. */
    fun band(earfcn: Int): Int? = range(earfcn)?.band

    /** The centre frequency of a downlink channel in MHz, or null outside the table. */
    fun mhz(earfcn: Int): Double? = range(earfcn)?.let { it.lowMhz + 0.1 * (earfcn - it.first) }

    /**
     * Operator names confirmed against a source. Anything else is shown as its code: a wrong
     * name is worse than a number.
     */
    private val OPERATORS = mapOf("334-020" to "Telcel")

    fun operator(plmn: String?): String = when (plmn) {
        null -> "operador sin identificar"
        else -> OPERATORS[plmn]?.let { "$it · $plmn" } ?: plmn
    }

    /** "MCC-MNC" from the two strings Android gives, or null when either is missing or not digits. */
    fun plmn(mcc: String?, mnc: String?): String? {
        if (mcc.isNullOrEmpty() || mnc.isNullOrEmpty()) return null
        if (!mcc.all(Char::isDigit) || !mnc.all(Char::isDigit)) return null
        // Two- and three-digit network codes are different codes: never pad one into the other.
        return "$mcc-$mnc"
    }

    private fun known(value: Int): Int? = value.takeIf { it != UNAVAILABLE }

    /**
     * A cell from the raw numbers of Android's `CellInfoLte`, where a missing field is
     * [UNAVAILABLE]. Null when there is no PCI: without it the cell cannot be told from another.
     * The band Android names wins over the one worked out from the channel.
     */
    fun fromRaw(
        pci: Int, earfcn: Int, tac: Int, ci: Int, mcc: String?, mnc: String?, bands: IntArray,
        bandwidthKhz: Int, rsrp: Int, rsrq: Int, rssnr: Int, registered: Boolean, ageMs: Long,
    ): Cell? {
        val id = known(pci)?.takeIf { it in 0..503 } ?: return null
        val channel = known(earfcn)
        return Cell(
            pci = id,
            plmn = plmn(mcc, mnc),
            // This terminal's modem names band 0, which is no band: only a real one wins.
            band = bands.firstOrNull { it > 0 } ?: channel?.let(::band),
            earfcn = channel,
            mhz = channel?.let(::mhz),
            widthMhz = known(bandwidthKhz)?.takeIf { it > 0 }?.let { it / 1000.0 },
            tac = known(tac),
            cellId = known(ci)?.toLong(),
            rsrpDbm = known(rsrp),
            rsrqDb = known(rsrq),
            snrDb = known(rssnr),
            serving = registered,
            ageMs = ageMs.coerceAtLeast(0),
        )
    }

    /** The list's order: the serving cell first, then strongest first, cells without a signal last. */
    fun sorted(cells: List<Cell>): List<Cell> =
        cells.sortedWith(
            compareByDescending<Cell> { it.serving }
                .thenByDescending { it.rsrpDbm ?: Int.MIN_VALUE }
                .thenBy { it.pci },
        )

    /**
     * Adds a batch of search results to what a search has found so far. A cell that comes again
     * replaces its earlier reading, so a long search does not list the same cell many times.
     */
    fun merge(found: List<Cell>, batch: List<Cell>): List<Cell> {
        val byKey = LinkedHashMap<String, Cell>()
        for (cell in found) byKey[cell.key] = cell
        for (cell in batch) byKey[cell.key] = cell
        return byKey.values.toList()
    }

    /** "12 s", "3 min": how long ago a reading was taken. */
    fun age(ms: Long): String = when {
        ms < 1_500 -> "ahora"
        ms < 90_000 -> "hace ${ms / 1000} s"
        else -> "hace ${ms / 60_000} min"
    }

    /** RSRP runs from about −140 dBm (nothing) to −60 dBm (next to the mast). */
    const val RSRP_LOW = -140
    const val RSRP_HIGH = -60

    /** 0..1 for a bar. */
    fun fraction(rsrpDbm: Int?): Float {
        val value = rsrpDbm ?: return 0f
        return ((value - RSRP_LOW).toFloat() / (RSRP_HIGH - RSRP_LOW)).coerceIn(0f, 1f)
    }

    /** One word for a signal level, by the usual RSRP thresholds. */
    fun quality(rsrpDbm: Int?): String = when {
        rsrpDbm == null -> "sin dato"
        rsrpDbm >= -90 -> "excelente"
        rsrpDbm >= -105 -> "buena"
        rsrpDbm >= -115 -> "regular"
        else -> "débil"
    }
}

/**
 * The last [windowMs] of one cell's signal, for the live view. A refresh in which the cell did
 * not appear is recorded as a miss, so the view can say how often the cell is really there.
 */
class History(private val windowMs: Long = 60_000) {
    class Point(val atMs: Long, val value: Int?)

    private val points = ArrayDeque<Point>()

    fun add(atMs: Long, value: Int?) {
        points.addLast(Point(atMs, value))
        while (points.isNotEmpty() && atMs - points.first().atMs > windowMs) points.removeFirst()
    }

    fun points(): List<Point> = points.toList()

    /** Share of refreshes in the window in which the cell was seen, 0..100; null with no data. */
    fun seenPercent(): Int? = if (points.isEmpty()) null else points.count { it.value != null } * 100 / points.size

    fun clear() = points.clear()
}
