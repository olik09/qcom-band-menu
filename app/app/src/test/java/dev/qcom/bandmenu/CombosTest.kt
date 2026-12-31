package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.Carrier
import dev.qcom.bandmenu.network.CarrierGroup
import dev.qcom.bandmenu.network.Metric
import dev.qcom.bandmenu.network.MetricKind
import dev.qcom.bandmenu.network.Neighbor
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.Rat
import dev.qcom.bandmenu.network.ServiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cells and channels are those of a site the feature was tried on. */
class CombosTest {

    private val b28 = LteCell(28, 9260, 256, -101.9)
    private val b3 = LteCell(3, 1450, 256, -113.8)
    private val b1 = LteCell(1, 500, 159, -111.8)
    private val cells = listOf(b28, b3, b1)
    private val now = SimState(BandConstants.ALL_RAT_TYPES, setOf(900), setOf(1), setOf(1, 3, 7, 28), setOf(40, 78), setOf(40, 78), NrMode.BOTH, UsageMode.VOICE)

    @Test
    fun allBandsTogetherComeFirst() {
        val all = allCombos(cells, setOf(40), emptySet())
        val every = setOf(1, 3, 28)
        assertEquals(Combo(every, setOf(40)), all[0])
        assertEquals(listOf(b1, b3, b28), all.subList(1, 4).map { it.main })
        assertTrue(all.subList(0, 4).all { it.lte == every && it.nr == setOf(40) })
    }

    @Test
    fun everyCombinationOnce() {
        val all = allCombos(cells, setOf(40), emptySet())
        // 7 LTE choices with and without n40, and 3 primaries for each of the two full sets.
        assertEquals(7 * 2 + 3 * 2, all.size)
        assertEquals(all.size, all.toSet().size)
        assertTrue(Combo(setOf(1, 3), setOf(40)) in all)
        assertTrue(Combo(setOf(28)) in all)
        assertEquals("two 5G bands: each and both", 3, allCombos(listOf(b3), setOf(40, 78), emptySet()).count { it.nr.isNotEmpty() })
        assertEquals(listOf(Combo(setOf(3)), Combo(emptySet(), setOf(78), sa = true)), allCombos(listOf(b3), emptySet(), setOf(78)))
        assertEquals(emptyList<Combo>(), allCombos(emptyList(), setOf(40), emptySet()))
    }

    @Test
    fun comboSetsOnlyWhatItNeeds() {
        val nsa = comboState(Combo(setOf(1, 3), setOf(40)), now, true)
        assertEquals(now.copy(nrMode = NrMode.NSA, lteBands = setOf(1, 3), nrNsaBands = setOf(40)), nsa)
        val lte = comboState(Combo(setOf(3)), now, true)
        assertFalse(RatType.NR in lte.ratMask)
        assertEquals(setOf(3), lte.lteBands)
        val sa = comboState(Combo(emptySet(), setOf(78), sa = true), now, true)
        assertEquals("LTE stays for calls", now.lteBands, sa.lteBands)
        assertTrue(RatType.LTE in sa.ratMask)
        assertEquals(setOf(40), comboState(Combo(setOf(3), setOf(40)), now, false).nrSaBands)
    }

    // ── Reading what is in use ──

    private fun c(role: String, band: String?, channel: String, pci: Int?, rsrp: Double?, mhz: Double? = 20.0) =
        Carrier(role, band, channel, mhz, "Active", pci, rsrp)
    private fun snap(mode: ServiceMode, lte: List<Carrier>, endc: List<Carrier>? = null, near: List<Neighbor> = emptyList()) =
        NetworkSnapshot(1, 0, 0, mode, "", null, null, emptyList(), emptyList(), listOf(CarrierGroup("Carrier aggregation", "", lte)),
            endc?.let { CarrierGroup("ENDC", "", it) }, near, emptyList(), emptyList(), emptyList())
    private fun near(earfcn: Long, pci: Int, rsrp: Double) =
        Neighbor(Rat.LTE, "EARFCN", earfcn, "PCI", pci.toString(), listOf(Metric("RSRP", MetricKind.RSRP, Rat.LTE, rsrp, "dBm")))

    private val p = c("P", "B28", "9260", 256, -101.9, 10.0)

    @Test
    fun cellsFromCarriersAndNeighbours() {
        val s = snap(ServiceMode.LTE, listOf(p, c("S1", "B3", "1450", 256, -113.8), c("S3", "B3", "1279", 394, -114.3)),
            near = listOf(near(500, 159, -111.8), near(1450, 9, -90.0), near(2850, 7, -125.0)))
        // The stronger B3 carrier, not the stronger neighbour; B7 is too weak to be a primary.
        assertEquals(listOf(b1, b3, b28), lteCells(s))
        assertEquals(28, primaryLteBand(s))
    }

    @Test
    fun nrBandsFromNsa() {
        val scg = c("SCG", "n40", "462270", 855, -100.0, null)
        val s = snap(ServiceMode.NR_NSA, listOf(p), listOf(p.copy(role = "MCG"), scg))
        assertEquals(setOf(40), nrBands(s, setOf(40, 78)))
        assertEquals("the NR leg isn't an LTE cell", listOf(b28), lteCells(s))
        // 3.6 GHz is in n77 and n78: only one of them was allowed.
        val both = snap(ServiceMode.NR_NSA, listOf(p), listOf(p, scg.copy(band = "n77/78", channel = "640000")))
        assertEquals(setOf(78), nrBands(both, setOf(40, 78)))
        assertEquals(setOf(77), nrBands(both, setOf(77)))
        assertEquals(emptySet<Int>(), nrBands(snap(ServiceMode.LTE, listOf(p)), setOf(40)))
    }

    // ── Results ──

    private val every = Combo(setOf(1, 3, 28), setOf(40))
    private fun res(combo: Combo, mbps: Double, bands: String, mode: ServiceMode = ServiceMode.NR_NSA) =
        ComboResult(combo, listOf(mbps), Aggregate(bands.split(" + ").size, 0.0, false, bands), mode)

    @Test
    fun fullOnlyWhenEveryBandWasUsed() {
        assertTrue(res(every, 90.0, "B28 + B3 + B1 + B3 + n40").full)
        assertFalse("what the network gave at first", res(every, 81.0, "B28 + n40").full)
        assertFalse(res(every, 81.0, "B28 + B3 + B1").full)
        assertFalse(ComboResult(every, failure = SpeedFinder.Failure.NO_SERVICE).full)
    }

    @Test
    fun bestPrefersFewerRestrictionsWhenClose() {
        val open = res(every, 95.0, "B28 + n40")
        val locked = res(every.copy(main = b3), 100.0, "B3 + n40")
        val small = res(Combo(setOf(3), setOf(40)), 98.0, "B3 + n40")
        assertEquals(open, bestCombo(listOf(locked, small, open)))
        assertEquals(locked.combo, bestCombo(listOf(locked.copy(runs = listOf(200.0)), small, open))?.combo)
        assertNull(bestCombo(listOf(ComboResult(every, failure = SpeedFinder.Failure.NO_SERVICE))))
    }

    @Test
    fun secondRunAverages() {
        val first = res(every, 80.0, "B28 + n40")
        val again = first.plus(res(every, 120.0, "B28 + B3 + B1 + n40"))
        assertEquals(100.0, again.mbps!!, 0.0)
        assertTrue(again.full)
        assertEquals("a failed second run changes nothing", first, first.plus(ComboResult(every, failure = SpeedFinder.Failure.DOWNLOAD)))
        assertEquals(listOf(100.0, null), ranked(listOf(ComboResult(every), again)).map { it.mbps })
    }

    @Test
    fun lteLockIsNamed() {
        assertEquals("B3, EARFCN 1279, PCI 256", LteCellLockState(true, listOf(LteCellLockEntry(256, 1279))).describe())
        assertEquals("B28, EARFCN 9260, PCI 256/24", LteCellLockState(true, listOf(LteCellLockEntry(256, 9260), LteCellLockEntry(24, 9260))).describe())
        assertNull(LteCellLockState(true).describe())
    }

    // ── The other site: B28 + B3 + B3 + n40 ──

    private fun pdsch(tb: Int) = dev.qcom.bandmenu.network.DiagCarrier(
        slot = 1, earfcn = 1450, pci = 394, band = 3, bandwidthMhz = 20.0, state = 1, rsrp = null, rsrq = null, sinr = null,
        transportBlocks = tb, mbps = 0.0, ulMbps = null, bler = null, mcs = null, rbs = null, modulation = null,
        rank = null, transmissionMode = null, txAntennas = null, rxAntennas = null)

    @Test
    fun aCarrierWithDataIsInUseWhateverItsState() {
        val s1 = c("S1", "B3", "1450", 394, -114.9).copy(state = "Configured", diag = pdsch(45))
        val s2 = c("S2", "B3", "1279", 256, -117.4, 15.0).copy(state = "Configured", diag = pdsch(0))
        val s = snap(ServiceMode.NR_NSA, listOf(p, s1, s2), listOf(p, s1, s2, c("SCG", "n40", "462270", 855, -102.0, null)))
        assertEquals(Aggregate(3, 30.0, false, "B28 + B3 + n40", ready = "B3"), aggregateOf(s))
    }

    @Test
    fun severalCellsOfABandAreTriedAsPrimary() {
        val other = LteCell(28, 9260, 394, -108.8)
        val weak = listOf(LteCell(28, 9260, 161, -110.0), LteCell(28, 9260, 159, -119.0))
        // The same cell heard twice counts once, at its best.
        val mains = mainCandidates(listOf(b28, other, b3, b28.copy(rsrp = -105.0)) + weak, 3)
        assertEquals(listOf(b3, b28, other, weak[0]), mains)
        val all = allCombos(listOf(b3, b28), setOf(40), emptySet(), mains)
        assertEquals(mains, all.subList(1, 5).map { it.main })
        assertTrue(all.subList(0, 5).all { it.nr == setOf(40) })
        assertEquals("one per band without 5G", 2, all.count { it.main != null && it.nr.isEmpty() })
    }

    @Test
    fun primaryCellIsReadWithItsPci() {
        assertEquals(b28, primaryLteCell(snap(ServiceMode.LTE, listOf(p))))
        assertNull(primaryLteCell(snap(ServiceMode.NR_SA, listOf(p))))
    }

    @Test
    fun unnamedNrCarrierGetsItsFrequencysBands() {
        // 3.6 GHz as DIAG lists it before the modem names the band; it read "B3 + ? + n40".
        val scg = c("SCG", null, "640704", 100, -100.0, null)
        val s = snap(ServiceMode.NR_NSA, listOf(p), listOf(p, scg, c("S1", "n40", "462270", 855, -102.0, null)))
        assertEquals("B28 + n77/78 + n40", aggregateOf(s)!!.bands)
        assertTrue(res(Combo(setOf(28), setOf(40, 78)), 211.0, "B28 + n77/78 + n40").full)
        assertFalse(res(Combo(setOf(28), setOf(41)), 211.0, "B28 + n77/78").full)
    }

    @Test
    fun aLockThatWasNotFollowedIsNotCredited() {
        // As seen: locked to PCI 394 on 1279, serving on 256.
        val want = LteCell(3, 1279, 394, -107.5)
        val real = LteCell(3, 1279, 256, -102.4)
        val combo = Combo(setOf(3), setOf(40, 78), main = want)
        val elsewhere = res(combo, 211.0, "B3 + n77/78 + n40").copy(on = real)
        assertFalse(elsewhere.mainHeld)
        assertTrue("signal differs from the scan's", elsewhere.copy(on = want.copy(rsrp = -99.0)).mainHeld)
        assertTrue(res(combo.copy(main = null), 1.0, "B3").copy(on = real).mainHeld)
        // Same speed without the lock: that is the one to recommend.
        val open = res(combo.copy(main = null), 195.0, "B3 + n77/78 + n40").copy(on = real)
        assertEquals(open, bestCombo(listOf(elsewhere, open)))
        assertEquals("the faster run's cell", real, res(combo, 10.0, "B3").copy(on = want).plus(elsewhere).on)
    }
}
