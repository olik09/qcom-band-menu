package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.Band
import dev.qcom.bandmenu.network.Carrier
import dev.qcom.bandmenu.network.CarrierGroup
import dev.qcom.bandmenu.network.LockRole
import dev.qcom.bandmenu.network.LockTarget
import dev.qcom.bandmenu.network.NetworkSnapshot
import dev.qcom.bandmenu.network.Rat
import dev.qcom.bandmenu.network.ServiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CellPlanTest {

    private val hw = HardwareBands(setOf(900), setOf(1), setOf(1, 3, 8, 28), setOf(40, 41, 77, 78))
    private val modem = ModemTraits(hw, independentNr = true, nrModeSettable = true)
    private val b3 = PlanCell(Rat.LTE, 1279, 159, 3)
    private val b28 = PlanCell(Rat.LTE, 9260, 394, 28)
    private val b1 = PlanCell(Rat.LTE, 500, 256, 1)
    private val n78 = PlanCell(Rat.NR, 640704, 855, 78, 30)
    private val n40 = PlanCell(Rat.NR, 462270, null, 40, 30)
    private val plan = listOf(b3, b28, b1, n78, n40).fold(CellPlan()) { p, c -> p.toggle(c) }

    @Test
    fun rolesFollowTheOrderAndCanBeChanged() {
        assertEquals(listOf("P", "S1", "S2", "P", "S1"), plan.cells.map { plan.role(it) })
        val moved = plan.primary(b1)
        assertEquals(listOf(b1, b3, b28), moved.lte)
        assertEquals("5G isn't touched", plan.nr, moved.nr)
        assertEquals("the next one takes over", "P", plan.toggle(b3).role(b28))
        assertNull(plan.toggle(b3).role(b3))
        // The table refreshes: the same cell with another signal or SCS is still the chosen one.
        assertEquals("P", plan.role(b3.copy(scsKhz = 15)))
    }

    @Test
    fun bandsToAllow() {
        assertEquals(setOf(1, 3, 28), plan.lteBands)
        assertEquals("3.6 GHz may be used as n77", setOf(40, 77, 78), plan.nrBands(hw.nr))
        val now = SimState(BandConstants.ALL_RAT_TYPES, setOf(900), setOf(1), hw.lte, hw.nr, hw.nr, NrMode.BOTH, UsageMode.VOICE)
        val s = plan.state(now, modem)
        assertEquals(NrMode.NSA, s.nrMode)
        assertEquals(setOf(1, 3, 28), s.lteBands)
        assertEquals(setOf(40, 77, 78), s.nrNsaBands)
        assertFalse("no 5G chosen", RatType.NR in CellPlan(lte = listOf(b3)).state(now, modem).ratMask)
        assertEquals("no 4G chosen", hw.lte, CellPlan(nr = listOf(n78)).state(now, modem).lteBands)
    }

    @Test
    fun rowsBecomeChoices() {
        val row = LockTarget(Rat.NR, LockRole.SERVING, "PCI", "—", "NARFCN", 462270, Band(Rat.NR, 40, "n40"))
        assertEquals(n40, planCell(row, emptyList(), hw.nr))
        assertNull(planCell(row.copy(rat = Rat.GSM), emptyList(), hw.nr))
    }

    // ── The check ──

    private fun c(role: String, band: String?, channel: Long, pci: Int?, state: String? = "Active") = Carrier(role, band, channel.toString(), 20.0, state, pci)
    private fun nsa(vararg c: Carrier) = NetworkSnapshot(1, 0, 0, ServiceMode.NR_NSA, "", null, null, emptyList(), emptyList(), emptyList(),
        CarrierGroup("ENDC", "", c.toList(), table = true, endc = true), emptyList(), emptyList(), emptyList(), emptyList())

    @Test
    fun everythingTogether() {
        val s = nsa(c("MCG", "B3", 1279, 159), c("S1", "B28", 9260, 161), c("S2", "B1", 500, 256, "Configured"),
            c("SCG", null, 640704, 855), c("S3", "n40", 462270, null))
        val r = checkPlan(plan, listOf(s))
        assertTrue(r.together)
        assertEquals(PlanStatus.READY, r.status[b1])
        assertEquals("a secondary's PCI is the network's choice", PlanStatus.ACTIVE, r.status[b28])
        assertEquals(PlanStatus.ACTIVE, r.status[n78])
        assertEquals(PlanStatus.ACTIVE, r.status[n40])
    }

    @Test
    fun whatTheNetworkDidInstead() {
        val s = nsa(c("MCG", "B3", 1279, 256), c("S1", "B28", 9260, 394), c("SCG", "n40", 462270, 855))
        val r = checkPlan(plan, listOf(s))
        assertFalse(r.together)
        assertEquals("another cell on the same channel", PlanStatus.MISSING, r.status[b3])
        assertEquals(PlanStatus.MISSING, r.status[n78])
        assertEquals(PlanStatus.OTHER_ROLE, checkPlan(plan.primary(b28), listOf(s)).status[b28])
        assertEquals(PlanStatus.OTHER_CHANNEL, checkPlan(CellPlan(listOf(b28, PlanCell(Rat.LTE, 1450, 394, 3))), listOf(s)).status.values.last())
    }

    @Test
    fun seenAtDifferentTimesIsNotTogether() {
        val p = CellPlan(listOf(b3, b28, b1))
        val one = nsa(c("MCG", "B3", 1279, 159), c("S1", "B28", 9260, 394))
        val two = nsa(c("MCG", "B3", 1279, 159), c("S1", "B1", 500, 256))
        val r = checkPlan(p, listOf(one, two))
        assertTrue(r.status.values.all { it == PlanStatus.ACTIVE })
        assertFalse(r.together)
        assertEquals(PlanStatus.MISSING, checkPlan(p, emptyList()).status[b3])
    }

    @Test
    fun whyThePrimaryWasMissed() {
        fun on(pci: Int, p: Double) = Carrier("P", "B28", "9260", 10.0, "Active", pci, p)
        fun near(pci: Int, p: Double) = dev.qcom.bandmenu.network.Neighbor(Rat.LTE, "EARFCN", 9260, "PCI", "$pci",
            listOf(dev.qcom.bandmenu.network.Metric("RSRP", dev.qcom.bandmenu.network.MetricKind.RSRP, Rat.LTE, p, "dBm")), Band(Rat.LTE, 28, "B28"))
        fun lte(c: Carrier, vararg n: dev.qcom.bandmenu.network.Neighbor) = NetworkSnapshot(1, 0, 0, ServiceMode.LTE, "", null, null, emptyList(), emptyList(),
            listOf(CarrierGroup("CA", "", listOf(c), table = true)), null, n.toList(), emptyList(), emptyList(), emptyList())
        val p = CellPlan(listOf(b28))
        val stayed = lte(on(256, -100.5), near(394, -106.9))
        assertEquals(PrimaryMiss(b28, LteCell(28, 9260, 256, -100.5), back = false, strongerBy = 6), primaryMiss(p, listOf(stayed, stayed)))
        assertTrue(primaryMiss(p, listOf(lte(on(394, -105.0)), stayed))!!.back)
        assertNull("there in the end", primaryMiss(p, listOf(stayed, lte(on(394, -105.0)))))
        assertNull("no 4G chosen", primaryMiss(CellPlan(nr = listOf(n78)), listOf(stayed)))
        assertNull(primaryMiss(p, emptyList()))
    }
}
