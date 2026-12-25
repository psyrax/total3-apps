package cc.iwakura.layer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every identifier in these tests is made up; 001-01 is the test network code. */
class CellsTest {
    private val none = Cells.UNAVAILABLE

    private fun raw(
        pci: Int = 101, earfcn: Int = 3050, tac: Int = 1000, ci: Int = 1234567,
        mcc: String? = "001", mnc: String? = "01", bands: IntArray = intArrayOf(),
        bandwidthKhz: Int = 20000, rsrp: Int = -90, rsrq: Int = -10, rssnr: Int = 12,
        registered: Boolean = false, ageMs: Long = 0,
    ) = Cells.fromRaw(pci, earfcn, tac, ci, mcc, mnc, bands, bandwidthKhz, rsrp, rsrq, rssnr, registered, ageMs)

    @Test fun channelsMapToTheirBandAndFrequency() {
        // First and last channel of a band, and published centre frequencies.
        assertEquals(7, Cells.band(2750)); assertEquals(2620.0, Cells.mhz(2750)!!, 1e-9)
        assertEquals(7, Cells.band(3449)); assertEquals(2689.9, Cells.mhz(3449)!!, 1e-9)
        assertEquals(3, Cells.band(1300)); assertEquals(1815.0, Cells.mhz(1300)!!, 1e-9)
        assertEquals(66, Cells.band(66786)); assertEquals(2145.0, Cells.mhz(66786)!!, 1e-9)
        assertEquals(28, Cells.band(9210)); assertEquals(758.0, Cells.mhz(9210)!!, 1e-9)
        assertEquals(2, Cells.band(600)); assertEquals(4, Cells.band(1950)); assertEquals(5, Cells.band(2400))
    }

    @Test fun aChannelOutsideTheTableHasNoBand() {
        assertNull(Cells.band(2700))    // between bands 5 and 7
        assertNull(Cells.mhz(2700))
        assertNull(Cells.band(-1))
        assertNull(Cells.band(none))
    }

    @Test fun aCompleteCellKeepsEverything() {
        val cell = raw(registered = true, ageMs = 2500)!!
        assertEquals(101, cell.pci); assertEquals("001-01", cell.plmn); assertEquals(7, cell.band)
        assertEquals(2650.0, cell.mhz!!, 1e-9); assertEquals(20.0, cell.widthMhz!!, 1e-9)
        assertEquals(1000, cell.tac); assertEquals(1234567L, cell.cellId)
        assertEquals(-90, cell.rsrpDbm); assertEquals(-10, cell.rsrqDb); assertEquals(12, cell.snrDb)
        assertTrue(cell.serving); assertEquals(2500, cell.ageMs)
    }

    @Test fun aNeighbourWithoutOperatorOrAreaIsStillACell() {
        val cell = raw(tac = none, ci = none, mcc = null, mnc = null, bandwidthKhz = none, rssnr = none)!!
        assertNull(cell.plmn); assertNull(cell.tac); assertNull(cell.cellId); assertNull(cell.widthMhz); assertNull(cell.snrDb)
        assertEquals(-90, cell.rsrpDbm)
        assertEquals("operador sin identificar", Cells.operator(cell.plmn))
    }

    @Test fun aCellWithoutPciIsDropped() {
        assertNull(raw(pci = none))
        assertNull(raw(pci = 504))
        assertNull(raw(pci = -1))
    }

    @Test fun aCellWithoutChannelHasNoFrequency() {
        val cell = raw(earfcn = none)!!
        assertNull(cell.earfcn); assertNull(cell.mhz); assertNull(cell.band)
    }

    @Test fun theBandAndroidNamesWinsOverTheTable() {
        assertEquals(4, raw(earfcn = 66786, bands = intArrayOf(4))!!.band)
        // Band 0 is what this terminal's modem reports: not a band, so the table decides.
        assertEquals(66, raw(earfcn = 66786, bands = intArrayOf(0))!!.band)
    }

    @Test fun aNegativeAgeFromClockSkewBecomesZero() {
        assertEquals(0, raw(ageMs = -40)!!.ageMs)
    }

    @Test fun operatorCodesAreBuiltOnlyFromDigits() {
        assertEquals("334-020", Cells.plmn("334", "020"))
        assertEquals("334-20", Cells.plmn("334", "20"))
        assertNull(Cells.plmn("334", ""))
        assertNull(Cells.plmn(null, "020"))
        assertNull(Cells.plmn("33a", "020"))
        assertEquals("Telcel · 334-020", Cells.operator("334-020"))
        assertEquals("001-01", Cells.operator("001-01"))
        assertEquals("334-20", Cells.operator("334-20"))   // not Telcel: a different code
    }

    @Test fun theListPutsTheServingCellFirstThenStrongest() {
        val weak = raw(pci = 1, rsrp = -120)!!
        val strong = raw(pci = 2, rsrp = -80)!!
        val serving = raw(pci = 3, rsrp = -100, registered = true)!!
        val silent = raw(pci = 4, rsrp = none)!!
        assertEquals(listOf(3, 2, 1, 4), Cells.sorted(listOf(weak, silent, strong, serving)).map { it.pci })
        assertTrue(Cells.sorted(emptyList()).isEmpty())
    }

    @Test fun repeatedSearchResultsReplaceTheEarlierReading() {
        val first = listOf(raw(pci = 1, rsrp = -100)!!, raw(pci = 2, rsrp = -110)!!)
        val again = listOf(raw(pci = 1, rsrp = -95)!!, raw(pci = 3, mnc = "02", rsrp = -105)!!)
        val merged = Cells.merge(first, again)
        assertEquals(listOf(1, 2, 3), merged.map { it.pci })
        assertEquals(-95, merged.first().rsrpDbm)
        // The same PCI and channel under another operator is another cell.
        assertEquals(2, Cells.merge(listOf(raw(pci = 9)!!), listOf(raw(pci = 9, mnc = "02")!!)).size)
        // An error half way through a search loses nothing: what was found stays as it was.
        assertEquals(first, Cells.merge(first, emptyList()))
    }

    @Test fun signalLevelsMapToBarAndWord() {
        assertEquals(0f, Cells.fraction(null), 0f)
        assertEquals(0f, Cells.fraction(-150), 0f)
        assertEquals(1f, Cells.fraction(-40), 0f)
        assertEquals(0.5f, Cells.fraction(-100), 1e-6f)
        assertEquals("excelente", Cells.quality(-85)); assertEquals("buena", Cells.quality(-100))
        assertEquals("regular", Cells.quality(-110)); assertEquals("débil", Cells.quality(-125))
        assertEquals("sin dato", Cells.quality(null))
    }

    @Test fun agesReadAsWords() {
        assertEquals("ahora", Cells.age(900)); assertEquals("hace 12 s", Cells.age(12_400)); assertEquals("hace 3 min", Cells.age(200_000))
    }

    @Test fun historyKeepsOneMinuteAndCountsMisses() {
        val history = History()
        assertNull(history.seenPercent())
        history.add(0, -100); history.add(5_000, null); history.add(10_000, -98); history.add(15_000, -97)
        assertEquals(75, history.seenPercent())
        history.add(66_000, -90)    // the reading at 0 and at 5 s fall out of the window
        assertEquals(listOf(10_000L, 15_000L, 66_000L), history.points().map { it.atMs })
        assertEquals(100, history.seenPercent())
        history.clear()
        assertTrue(history.points().isEmpty())
    }

    @Test fun selfTestCellsAreInventedAndConsistent() {
        for (step in 0 until 6) {
            val cells = SelfTest.cells(step)
            assertEquals(1, cells.count { it.serving })
            assertTrue(cells.all { it.plmn == null || it.plmn!!.startsWith("001-") })
            assertTrue(cells.all { it.earfcn == null || Cells.band(it.earfcn!!) == it.band })
        }
        assertFalse(SelfTest.cells(2).any { it.pci == 31 })
        assertTrue(SelfTest.otherNetworks().all { it.plmn!!.startsWith("001-") })
    }
}
