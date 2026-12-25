package cc.iwakura.layer

/**
 * Made-up cells for `--ez selftest true`: the screens can be shown and captured without asking
 * the modem. Every identifier here is invented (operator code 001-01 is the test network).
 */
object SelfTest {
    /** A serving cell and three neighbours whose signal wanders a little with each refresh. */
    fun cells(step: Int): List<Cell> {
        val drift = intArrayOf(0, -2, 1, -4, 2, -1)[step % 6]
        return listOf(
            Cell(pci = 101, plmn = "001-01", band = 7, earfcn = 3050, mhz = Cells.mhz(3050), widthMhz = 20.0,
                tac = 1000, cellId = 1234567, rsrpDbm = -88 + drift, rsrqDb = -9, snrDb = 14, serving = true),
            Cell(pci = 102, band = 7, earfcn = 3050, mhz = Cells.mhz(3050), rsrpDbm = -101 - drift, rsrqDb = -13),
            Cell(pci = 240, band = 66, earfcn = 66786, mhz = Cells.mhz(66786), rsrpDbm = -112 + drift, rsrqDb = -15),
            // Seen in two refreshes out of three, like a cell at the edge of reception.
            Cell(pci = 31, band = 4, earfcn = 2175, mhz = Cells.mhz(2175), rsrpDbm = -121, rsrqDb = -18, ageMs = 12_000),
        ).filterIndexed { index, _ -> index != 3 || step % 3 != 2 }
    }

    fun otherNetworks(): List<Cell> = Cells.sorted(listOf(
        Cell(pci = 101, plmn = "001-01", band = 7, earfcn = 3050, mhz = Cells.mhz(3050), rsrpDbm = -88, serving = true),
        Cell(pci = 17, plmn = "001-02", band = 2, earfcn = 900, mhz = Cells.mhz(900), rsrpDbm = -97),
        Cell(pci = 388, plmn = "001-03", band = 28, earfcn = 9410, mhz = Cells.mhz(9410), rsrpDbm = -109),
    ))
}
