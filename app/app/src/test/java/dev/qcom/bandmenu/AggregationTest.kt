package dev.qcom.bandmenu

import dev.qcom.bandmenu.SpeedFinder.Failure
import dev.qcom.bandmenu.SpeedFinder.Result
import dev.qcom.bandmenu.network.Carrier
import dev.qcom.bandmenu.network.CarrierGroup
import dev.qcom.bandmenu.network.CellCard
import dev.qcom.bandmenu.network.Field
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.Rat
import dev.qcom.bandmenu.network.ServiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AggregationTest {

    private val hw = HardwareBands(gsm = setOf(900, 1800), wcdma = setOf(1, 8), lte = setOf(1, 3, 28), nr = setOf(1, 41, 78))
    private val all = SimBandFilter(hw.gsm, hw.wcdma, hw.lte, hw.nr, hw.nr)
    private val open = SimState(BandConstants.ALL_RAT_TYPES, hw.gsm, hw.wcdma, hw.lte, hw.nr, hw.nr, NrMode.BOTH, UsageMode.DATA)
    private val locked = open.copy(lteBands = setOf(3), nrSaBands = setOf(78), nrNsaBands = setOf(78), nrMode = NrMode.SA)

    private fun cmds(target: SimState, current: SimState?, independent: Boolean = true, settable: Boolean = true) =
        bandCommands(target, current, true, independent, nrModeCommand(target, current, true, settable)).map { it.getString("cmd") }

    // ── Presets ──

    @Test
    fun presets_openWhatTheyNeed() {
        assertEquals(open, presetState(AggregationPreset.AUTO, locked, all, true))
        val nsa = presetState(AggregationPreset.LTE_NR, locked, all, true)
        assertEquals(NrMode.NSA, nsa.nrMode)
        assertEquals(hw.lte, nsa.lteBands)
        assertEquals(hw.nr, nsa.nrNsaBands)
        assertEquals("SA list is not this preset's business", setOf(78), nsa.nrSaBands)
    }

    @Test
    fun presets_neverDropLteOrTouch2g3g() {
        AggregationPreset.entries.forEach { p ->
            val s = presetState(p, open.copy(ratMask = setOf(RatType.NR, RatType.GSM), gsmBands = setOf(900)), all, true)
            assertTrue("$p keeps LTE for calls", RatType.LTE in s.ratMask)
            assertTrue(RatType.GSM in s.ratMask)
            assertFalse(RatType.WCDMA in s.ratMask)
            assertEquals(setOf(900), s.gsmBands)
            assertEquals(p != AggregationPreset.LTE && p != AggregationPreset.LTE_MID, RatType.NR in s.ratMask)
        }
    }

    @Test
    fun presets_oneNrMask_setsBothLists() {
        // nr_set sends the NSA list, so an SA preset must fill it too.
        val s = presetState(AggregationPreset.NR, locked, all, false)
        assertEquals(hw.nr, s.nrNsaBands)
        assertTrue("nr_set" in cmds(s, locked, independent = false))
    }

    @Test
    fun presets_respectHiddenBands() {
        val s = presetState(AggregationPreset.AUTO, locked, all.copy(lte = setOf(1, 3)), true)
        assertEquals(setOf(1, 3), s.lteBands)
    }

    // ── Limits ──

    @Test
    fun limits() {
        assertEquals(emptyList<AggregationLimit>(), aggregationLimits(open, CellLockState(), hw))
        assertEquals(
            listOf(AggregationLimit.SA_ONLY, AggregationLimit.ONE_NR_BAND, AggregationLimit.ONE_LTE_BAND),
            aggregationLimits(locked, CellLockState(), hw)
        )
        val locks = CellLockState(
            LteCellLockState(true, listOf(LteCellLockEntry(1, 1300))),
            NrCellLockState(valid = true, type = "pci", pciLock = NrPciLock(12, 30, 640000, setOf(78)))
        )
        assertEquals(listOf(AggregationLimit.NR_CELL_LOCK, AggregationLimit.LTE_CELL_LOCK), aggregationLimits(open, locks, hw))
        assertEquals(listOf(AggregationLimit.LTE_CELL_LOCK), aggregationLimits(open, CellLockState(), hw, earfcnOnlyLock = true))
        assertEquals("unread state", emptyList<AggregationLimit>(), aggregationLimits(SimState(), CellLockState(), hw))
        assertEquals(listOf(AggregationLimit.NO_NR), aggregationLimits(open.copy(ratMask = setOf(RatType.LTE)), CellLockState(), hw))
    }

    // ── Commands (the Bands page's Apply uses these too) ──

    @Test
    fun commands_onlyWhatChanged() {
        assertEquals(emptyList<String>(), cmds(open, open))
        assertEquals(listOf("nr_sa_set"), cmds(open.copy(nrSaBands = setOf(78)), open))
        assertEquals(listOf("lte_set", "mode_set"), cmds(open.copy(lteBands = setOf(3), nrMode = NrMode.NSA), open))
        assertEquals(listOf("usage_pref_set"), cmds(open.copy(usageMode = UsageMode.VOICE), open))
    }

    @Test
    fun commands_ratFirstThenEveryBand() {
        val masks = listOf("rat_set", "gsm_set", "wcdma_set", "lte_set", "nr_nsa_set", "nr_sa_set")
        assertEquals(masks, cmds(open.copy(ratMask = setOf(RatType.LTE)), open))
        // Unreadable state: everything, the mode and usage included.
        assertEquals(masks + "mode_set" + "usage_pref_set", cmds(open, null))
        assertEquals(masks + "usage_pref_set", cmds(open, SimState()))
    }

    @Test
    fun commands_modeNotSettable() {
        assertEquals(emptyList<String>(), cmds(open.copy(nrMode = NrMode.SA), open, settable = false))
    }

    @Test
    fun savedStateSurvives() {
        assertEquals(locked, SimStateCodec.decode(SimStateCodec.encode(locked)))
        assertNull(SimStateCodec.decode("{}"))
        assertNull(SimStateCodec.decode("junk"))
    }

    // ── What is aggregated ──

    private fun snap(mode: ServiceMode, groups: List<CarrierGroup> = emptyList(), endc: CarrierGroup? = null, cells: List<CellCard> = emptyList()) =
        NetworkSnapshot(1, 0, 0, mode, "", null, null, emptyList(), cells, groups, endc, emptyList(), emptyList(), emptyList(), emptyList())

    private fun c(role: String, band: String?, mhz: Double?, state: String? = "Active") = Carrier(role, band, "0", mhz, state, 1)

    @Test
    fun aggregate_lteCountsOnlyActiveScells() {
        val g = CarrierGroup("Carrier aggregation", "", listOf(c("P", "B3", 20.0, "Primary"), c("S1", "B1", 15.0), c("S2", "B28", 10.0, "Configured")))
        assertEquals(Aggregate(2, 35.0, true, "B3 + B1", ready = "B28"), aggregateOf(snap(ServiceMode.LTE, listOf(g))))
    }

    @Test
    fun aggregate_endc() {
        val g = CarrierGroup("ENDC", "", listOf(c("MCG", "B3", 20.0, "Primary"), c("SCG", "n78", 100.0, "Primary"), c("S1", "n41", null, null)))
        assertEquals(Aggregate(3, 120.0, false, "B3 + n78 + n41"), aggregateOf(snap(ServiceMode.NR_NSA, endc = g)))
    }

    @Test
    fun aggregate_saWithoutDiagTakesThePrimaryFromItsCard() {
        val card = CellCard("NR primary cell", Rat.NR, listOf(Field("Band", "n78"), Field("Bandwidth", "100 MHz")), emptyList())
        val scells = CarrierGroup("NR aggregation", "", listOf(Carrier("n41", null, "504990", null, null, null)))
        assertEquals(Aggregate(2, 100.0, false, "n78 + n41"), aggregateOf(snap(ServiceMode.NR_SA, listOf(scells), cells = listOf(card))))
        assertNull(aggregateOf(snap(ServiceMode.NO_SERVICE)))
    }

    // ── Finder ──

    @Test
    fun steadyRate_ignoresTheSlowStart() {
        // 2 s of nothing much, then 100 MB/s, sampled every 200 ms.
        val s = (0..30).map { i -> i * 200_000_000L to (if (i <= 10) i * 100_000L else 1_000_000L + (i - 10) * 20_000_000L) }
        assertEquals(800.0, steadyMbps(s), 1.0)
        // Two points: the whole of it.
        assertEquals(800.0, steadyMbps(listOf(0L to 0L, 1_000_000_000L to 100_000_000L)), 0.1)
        // Waiting for the first data isn't slowness.
        assertEquals(800.0, steadyMbps(listOf(0L to 0L, 5_000_000_000L to 0L) + (1..10).map { 5_000_000_000L + it * 200_000_000L to it * 20_000_000L }), 1.0)
        assertEquals(0.0, steadyMbps(listOf(0L to 0L)), 0.0)
    }

    @Test
    fun steadyRate_isWhatLastsNotAShortBurst() {
        // 20 Mbps for 12 s, with 2 s at 112 in the middle.
        var b = 0L
        val s = (0..60).map { i -> if (i > 0) b += if (i in 26..35) 2_800_000L else 500_000L; i * 200_000_000L to b }
        assertEquals((8 * 20 + 2 * 112) / 10.0, steadyMbps(s), 1.0)
    }

    @Test
    fun best_prefersTheFlexibleSettingWhenClose() {
        val mine = Result(null, 300.0)
        val auto = Result(AggregationPreset.AUTO, 600.0)
        val nsa = Result(AggregationPreset.LTE_NR, 640.0)
        assertEquals(auto, bestResult(listOf(mine, auto, nsa)))
        assertEquals(nsa, bestResult(listOf(mine, auto, nsa.copy(mbps = 900.0))).let { it?.copy(mbps = 640.0) })
        assertEquals("already best", mine.copy(mbps = 620.0), bestResult(listOf(mine.copy(mbps = 620.0), auto, nsa)))
    }

    @Test
    fun best_skipsFailedAndNotOffered() {
        val fallback = Result(AggregationPreset.NR, 900.0, mode = ServiceMode.LTE, reached = false)
        val mine = Result(null, 100.0)
        assertEquals(mine, bestResult(listOf(mine, fallback, Result(AggregationPreset.LTE, failure = Failure.NO_SERVICE))))
        assertNull(bestResult(listOf(fallback)))
    }

    @Test
    fun sameSettings_ignoresWhatOneMaskCantHold() {
        val a = open.copy(nrSaBands = setOf(1))
        assertFalse(sameSettings(a, open, independentNr = true))
        assertTrue(sameSettings(a, open, independentNr = false))
        assertFalse(sameSettings(open.copy(nrMode = NrMode.SA), open, true))
    }

    // ── Stock ──

    @Test
    fun stock_nothingLeftWhenAllIsOpen() {
        val auto = PlmnLockState(valid = true, mode = "automatic")
        val unlocked = CellLockState(LteCellLockState(true), NrCellLockState(true, "none"))
        val stock = open.copy(usageMode = UsageMode.VOICE)
        assertEquals(emptyList<StockItem>(), notStock(stock, unlocked, auto, hw))
        // Bands beyond the hardware list, or an unknown mode, aren't a leftover.
        assertEquals(emptyList<StockItem>(), notStock(stock.copy(lteBands = hw.lte + 71, nrMode = NrMode.UNKNOWN), unlocked, auto, hw))
        // A modem without 2G and 3G doesn't have to report them.
        val lteOnly = HardwareBands(lte = setOf(1, 3))
        assertEquals(emptyList<StockItem>(), notStock(SimState(setOf(RatType.LTE), lteBands = setOf(1, 3)), unlocked, auto, lteOnly))
    }

    @Test
    fun stock_namesEverythingLeft() {
        val s = SimState(setOf(RatType.LTE), setOf(900), setOf(1), setOf(3), hw.nr, setOf(78), NrMode.SA, UsageMode.DATA)
        val locks = CellLockState(LteCellLockState(true, listOf(LteCellLockEntry(1, 1300))), NrCellLockState(true, "arfcn", arfcnLock = listOf(NrArfcnLockEntry(640000, 30))))
        assertEquals(StockItem.entries - StockItem.EARFCN_LOCK, notStock(s, locks, PlmnLockState(true, "manual"), hw))
    }

    @Test
    fun nrLock_needsSomethingItIsLockedTo() {
        // Parsed as the daemon sends it when the modem's reply has no type.
        fun parse(nr: String) = JsonStateParser.parseCellLockState(org.json.JSONObject("""{"nr_cell_lock":$nr}""")).nr
        val untyped = parse("""{"valid":true,"type":"unknown","type_raw":99,"pci_lock":null,"arfcn_lock":null,"multi_pci_lock":null,"gnb_allowlist":null}""")
        assertFalse(untyped.active)
        assertNull(untyped.describe())
        val zeroed = parse("""{"valid":true,"type":"pci","type_raw":0,"pci_lock":{"pci":0,"scs_khz":0,"arfcn":0,"bands":[]},"arfcn_lock":[]}""")
        assertFalse(zeroed.active)
        val real = parse("""{"valid":true,"type":"pci","type_raw":0,"pci_lock":{"pci":0,"scs_khz":30,"arfcn":640000,"bands":[78]}}""")
        assertTrue("PCI 0 is a real cell", real.active)
        assertEquals("ARFCN 640000, PCI 0", real.describe())
        assertEquals("gNB 5", parse("""{"valid":true,"type":"gnb_allowlist","type_raw":4,"gnb_allowlist":{"gnb_ids":[5],"id_bits":22}}""").describe())
        assertFalse(parse("""{"valid":true,"type":"none","type_raw":2}""").active)
        assertTrue(NrCellLockState(true, "multi_pci", 3, multiPciLock = true).active)
    }

    // ── Without low bands ──

    @Test
    fun midPresets_dropOnlyLowLteBands() {
        val nsa = presetState(AggregationPreset.LTE_NR_MID, open, all, true)
        assertEquals(setOf(1, 3), nsa.lteBands)
        assertEquals(NrMode.NSA, nsa.nrMode)
        assertEquals(hw.nr, nsa.nrNsaBands)
        assertEquals(setOf(1, 3), presetState(AggregationPreset.LTE_MID, open, all, true).lteBands)
    }

    @Test
    fun midPresets_onlyWhereTheyMakeADifference() {
        val mid = setOf(AggregationPreset.LTE_NR_MID, AggregationPreset.LTE_MID)
        assertTrue(availablePresets(hw, all).containsAll(mid))
        assertTrue("no low bands to drop", availablePresets(hw, all.copy(lte = setOf(1, 3))).none { it in mid })
        assertTrue("nothing would be left", availablePresets(hw, all.copy(lte = setOf(28))).none { it in mid })
        assertEquals(listOf(AggregationPreset.AUTO, AggregationPreset.LTE, AggregationPreset.LTE_MID), availablePresets(hw.copy(nr = emptySet()), all))
    }

    @Test
    fun best_noLowBandsMustBeClearlyFaster() {
        val full = Result(AggregationPreset.LTE_NR, 80.0)
        val mid = Result(AggregationPreset.LTE_NR_MID, 85.0)
        assertEquals(full, bestResult(listOf(full, mid)))
        assertEquals(AggregationPreset.LTE_NR_MID, bestResult(listOf(full, mid.copy(mbps = 120.0)))?.preset)
    }
}
