package dev.qcom.bandmenu

import dev.qcom.bandmenu.ComboFinder.Stage
import dev.qcom.bandmenu.network.Rat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The scans, tests and locks from start to finish against [FakeModem], with stops, failures and restarts in between. */
class FindersTest {
    private val time = VirtualTime()
    private val context = FakeContext()
    private val modem = FakeModem(time, context)
    private var engine = FakeEngine(time, modem, context)
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + time)
    private var combos = ComboFinder(engine, lock, scope)
    private val traits = ModemTraits(modem.hw, independentNr = true, nrModeSettable = true)
    private val bands = SimBandFilter(modem.hw.gsm, modem.hw.wcdma, modem.hw.lte, modem.hw.nr, modem.hw.nr)
    private val stock = modem.state
    private val state get() = combos.state.value

    private fun assertUntouched(want: SimState = stock) {
        assertEquals(want, modem.state)
        assertEquals("nothing left to put back", emptySet<Int>(), engine.interrupted.value)
        assertFalse(lock.isLocked)
    }

    private fun scan() { combos.scan(1, traits, bands); time.run() }

    // ── Scan ──

    @Test
    fun aScanFindsEverythingAndPutsTheSettingsBack() {
        scan()
        assertEquals(Stage.READY, state.stage)
        assertEquals(listOf(1, 3, 28), state.cells.map { it.band })
        assertEquals(setOf(40, 78), state.nrNsa)
        assertEquals(emptySet<Int>(), state.nrSa)
        assertFalse(state.partial)
        assertNull(state.error)
        assertUntouched()
    }

    @Test
    fun stoppingAScanAtAnyMomentKeepsWhatItFound() {
        scan()
        val whole = time.ms
        var some = 0
        for (at in 500L..whole step 1700L) {
            val t = FindersTest()
            t.combos.scan(1, t.traits, t.bands)
            t.time.run { t.time.ms >= at }
            val seen = t.state.cells.map { it.band }
            val nr = t.state.nrNsa
            t.combos.stop()
            t.time.run()
            assertEquals("stopped at $at", if (seen.isEmpty()) Stage.IDLE else Stage.READY, t.state.stage)
            assertTrue(t.state.cells.map { it.band }.containsAll(seen))
            assertTrue(t.state.nrNsa.containsAll(nr))
            t.assertUntouched()
            if (seen.isNotEmpty() && t.state.partial) {
                some++
                // And they can be used.
                val c = Combo(seen.toSet(), nr)
                t.combos.use(1, t.traits, c)
                t.time.run()
                assertEquals(seen.toSet(), t.modem.state.lteBands)
            }
        }
        assertTrue("most stops leave something to choose ($some)", some > 5)
    }

    @Test
    fun aStoppedOrFailedRescanKeepsTheOldList() {
        scan()
        val old = state.cells
        combos.scan(1, traits, bands)
        val t0 = time.ms
        time.run { time.ms > t0 + 1000 }
        combos.stop(); time.run()
        assertEquals(old, state.cells)
        assertEquals(Stage.READY, state.stage)

        engine.serversUp = false
        scan()
        assertEquals(old, state.cells)
        assertEquals(SpeedFinder.RunError.NO_SERVER, state.error)
        assertUntouched()
    }

    @Test
    fun cellLocksDontHideBandsFromAScanAndComeBack() {
        modem.lteLock = listOf(LteCellLockEntry(pci = 256, earfcn = 9260))
        modem.nrLock = listOf(640704, 855, 30, 78)
        val locks = modem.lteLock to modem.nrLock
        scan()
        assertEquals(listOf(1, 3, 28), state.cells.map { it.band })
        assertEquals(setOf(40, 78), state.nrNsa)
        assertEquals(locks, modem.lteLock to modem.nrLock)
        assertUntouched()

        modem.nrLock = listOf(462270, null, 30, null)
        scan()
        assertEquals("a frequency lock too", listOf(462270, null, 30, null), modem.nrLock)
    }

    // ── Tests ──

    @Test
    fun aTestRanksByMeasuredSpeed() {
        scan()
        combos.test(1, traits, allCombos(state.cells, state.nrNsa, state.nrSa, state.mains), 50)
        time.run()
        assertEquals(Stage.DONE, state.stage)
        assertTrue(state.left.isEmpty())
        val best = bestCombo(state.results)!!
        assertEquals("B3 + B28 + B1 + n40 + n78 at 1 Mbps for each MHz", 195.0, best.mbps!!, 10.0)
        assertTrue(best.combo.nr.containsAll(setOf(40, 78)))
        assertEquals("the best are measured twice", 3, state.results.count { it.runs.size == 2 })
        assertTrue(state.results.filter { it.combo.main != null }.all { it.mainHeld && it.on != null })
        assertUntouched()
    }

    @Test
    fun aStoppedTestKeepsItsResultsAndCanGoOn() {
        scan()
        val list = allCombos(state.cells, state.nrNsa, state.nrSa, state.mains)
        combos.test(1, traits, list, 30)
        time.run { state.results.size == 4 }
        combos.stop(); time.run()
        assertEquals(Stage.DONE, state.stage)
        assertEquals(4, state.results.size)
        assertEquals(list.drop(4), state.left)
        assertNotNull(bestCombo(state.results))
        assertUntouched()

        combos.toBands()
        assertEquals(Stage.READY, state.stage)
        combos.toResults()
        assertEquals(Stage.DONE, state.stage)

        combos.test(1, traits, state.left, state.megabytes, more = true)
        time.run()
        assertEquals(list, state.results.map { it.combo })
        assertEquals(state.total, state.done)
        assertTrue(state.left.isEmpty())
        assertUntouched()
    }

    @Test
    fun aModemThatIgnoresTheLockIsNoticed() {
        modem.followsLteLock = false
        scan()
        // Never the strongest of its band, so the phone isn't on it by chance either.
        val main = LteCell(3, 1450, 394, -110.0)
        val sets = listOf(setOf(1, 3, 28), setOf(3, 28), setOf(1, 3), setOf(3))
        combos.test(1, traits, sets.map { Combo(it, main = main) } + sets.map { Combo(it) }, 30)
        time.run()
        assertEquals(3 + 4, state.results.size)
        assertTrue(state.mainIgnored)
        assertTrue("skipped, not waiting to be tested", state.left.isEmpty())
        assertEquals(state.total, state.done)
        assertTrue(state.results.any { !it.mainHeld })
        assertUntouched()
    }

    @Test
    fun choosingAResultAppliesItAndAutomaticUndoesIt() {
        scan()
        val main = state.mains.first { it.band == 3 && it.pci == 394 }
        val got = mutableListOf<ComboFinder.Applied>()
        scope.launch { combos.applied.collect { got += it } }
        combos.use(1, traits, Combo(setOf(1, 3, 28), setOf(40, 78), main = main))
        time.run()
        assertEquals(394, modem.on!!.pci)
        assertTrue(got.last().moved!!.held)
        assertEquals(setOf(40, 78), modem.state.nrNsaBands)
        assertEquals(listOf(LteCellLockEntry(394, 1450)), modem.lteLock)

        combos.openAll(1, traits, bands)
        time.run()
        assertEquals(emptyList<LteCellLockEntry>(), modem.lteLock)
        assertEquals(stock, modem.state)
        assertEquals("a new search, not the cell it was locked to", 28, modem.on!!.band)
        assertUntouched()
        assertFalse(combos.opening.value)
    }

    // ── What can go wrong ──

    @Test
    fun anAppThatIsKilledPutsItRightNextTime() {
        modem.nrLock = listOf(640704, 855, 30, 78)
        modem.lteLock = listOf(LteCellLockEntry(256, 9260))
        val locks = modem.lteLock to modem.nrLock
        combos.scan(1, traits, bands)
        time.run { state.nrNsa.isNotEmpty() }
        assertTrue(modem.state != stock)
        // A new process: only what's on disk is left.
        engine = FakeEngine(time, modem, context)
        assertEquals(setOf(1), engine.interrupted.value)
        val speed = SpeedFinder(engine, Mutex(), scope)
        val old = combos
        combos = ComboFinder(engine, lock, scope)
        speed.restoreInterrupted(1, traits)
        val t0 = time.ms
        time.run { engine.interrupted.value.isEmpty() || time.ms > t0 + 30_000 }
        assertEquals(stock, modem.state)
        assertEquals(locks, modem.lteLock to modem.nrLock)
        old.stop()
    }

    @Test
    fun aRestoreThatFailsIsKeptForLater() {
        combos.scan(1, traits, bands)
        time.run { modem.state.lteBands != stock.lteBands }
        modem.fail = { if (it == "lte_set") "busy" else null }
        combos.stop(); time.run()
        assertEquals(SpeedFinder.RunError.RESTORE_FAILED, state.error)
        assertEquals(setOf(1), engine.interrupted.value)
        modem.fail = { null }
        SpeedFinder(engine, lock, scope).restoreInterrupted(1, traits)
        time.run()
        assertUntouched()
    }

    @Test
    fun aBrokenConnectionEndsTheRunNotTheApp() {
        scan()
        combos.test(1, traits, listOf(Combo(setOf(3)), Combo(setOf(28))), 30)
        time.run { state.results.size == 1 }
        modem.fail = { throw java.io.IOException("Not connected") }
        time.run()
        assertFalse(state.running)
        assertEquals(setOf(1), engine.interrupted.value)
        modem.fail = { null }
        SpeedFinder(engine, lock, scope).restoreInterrupted(1, traits)
        time.run()
        assertUntouched()
    }

    private fun speedRun(f: SpeedFinder) {
        f.start(SpeedFinder.Request(1, traits, bands, "", 100)); time.run()
        assertEquals(SpeedFinder.Stage.DONE, f.state.value.stage)
    }

    /** As on a OnePlus 15: the result was led by n78, and seconds after choosing it n40 led. */
    @Test
    fun aChosenResultIsLockedToTheCellsItRanOn() {
        val f = SpeedFinder(engine, lock, scope)
        speedRun(f)
        val r = f.state.value.results.first { it.preset == AggregationPreset.LTE_NR }
        assertEquals(listOf(28 to 256), r.cells.lte.map { it.band to it.pci })
        assertEquals(listOf(462270L to 700), r.cells.nr.map { it.channel to it.pci })
        assertTrue("nothing is locked by testing", modem.lteLock.isEmpty() && modem.nrLock == null)
        assertUntouched()

        val target = presetState(r.preset!!, f.state.value.original!!, bands, true)
        val said = mutableListOf<ComboFinder.Applied>()
        scope.launch { combos.applied.collect { said += it } }
        combos.lockTo(1, traits, { target }, r.cells); time.run()
        assertEquals(listOf(LteCellLockEntry(256, 9260)), modem.lteLock)
        assertEquals(listOf(462270, 700, 30), modem.nrLock!!.take(3))
        assertEquals(target.lteBands, modem.state.lteBands)
        assertEquals(r.cells, said.single().cells)
        assertTrue(said.single().moved!!.held)
        assertFalse(combos.opening.value)

        // Another test isn't held to those cells, and they come back after it.
        val locks = modem.lteLock to modem.nrLock
        speedRun(f)
        val again = f.state.value.results
        assertTrue("${again.map { it.failure }}", again.any { it.preset == AggregationPreset.LTE_MID && it.failure == null })
        assertEquals(locks, modem.lteLock to modem.nrLock)

        // Other bands release them.
        scope.launch { engine.dropMain(1) }; time.run()
        assertTrue(modem.lteLock.isEmpty() && modem.nrLock == null)
    }

    /** As on a OnePlus 15: locked to one weak cell, it fell to 2G while others on the channel were as strong. */
    @Test
    fun cellsAboutAsStrongMayStandIn() {
        fun near(pci: Int, rsrp: Double, ch: Long = 9260) = dev.qcom.bandmenu.network.Neighbor(Rat.LTE, "EARFCN", ch, "PCI", "$pci",
            listOf(dev.qcom.bandmenu.network.Metric("RSRP", dev.qcom.bandmenu.network.MetricKind.RSRP, Rat.LTE, rsrp, "dBm")), null)
        val s = modem.snapshot().copy(neighbors = listOf(near(4, -101.5), near(259, -104.0), near(310, -107.5), near(7, -90.0, 1279)))
        val cells = mainCells(listOf(s, s), modem.hw.nr)
        assertEquals(256, cells.lte.single().pci)
        assertEquals("310 is too weak, 7 is on another channel", listOf(4, 259), cells.backups)
        assertEquals("B28 \u00B7 256 (4, 259)", cells.mainsLabel)

        combos.lockTo(1, traits, { it }, cells); time.run()
        assertEquals(setOf(256, 4, 259).map { LteCellLockEntry(it, 9260) }.toSet(), modem.lteLock.toSet())
        val f = SpeedFinder(engine, lock, scope)
        speedRun(f)
        assertTrue("a test isn't held to them", f.state.value.results.any { it.preset == AggregationPreset.LTE_MID && it.failure == null })
        assertEquals(3, modem.lteLock.size)
        assertEquals("back on the locked cell after the test", 256 to 28, modem.on!!.let { it.pci to it.band })
        // Standing on a backup is as good: no restart for it.
        val before = engine.restarts
        var moved: SpeedEngine.Moved? = null
        scope.launch { kotlinx.coroutines.delay(5000); moved = engine.moveTo(1, LteCellLockEntry(4, 9260), traits, restart = true, backups = listOf(256)) }; time.run()
        assertTrue(moved!!.held)
        assertEquals(before, engine.restarts)
        scope.launch { engine.dropMain(1) }; time.run()
        assertTrue(modem.lteLock.isEmpty())
    }

    @Test
    fun aLockSetByHandStaysOnDuringASpeedTest() {
        modem.lteLock = listOf(LteCellLockEntry(394, 1450))
        val f = SpeedFinder(engine, lock, scope)
        f.start(SpeedFinder.Request(1, traits, bands, "", 100))
        time.run { assertEquals(listOf(LteCellLockEntry(394, 1450)), modem.lteLock); false }
    }

    @Test
    fun aCombinationCanBeLockedToItsCells() {
        scan()
        combos.test(1, traits, listOf(Combo(setOf(3), setOf(78))), 30); time.run()
        val r = state.results.single()
        combos.lockTo(1, traits, { comboState(r.combo, it, true) }, r.cells); time.run()
        assertEquals(setOf(3), modem.state.lteBands)
        assertEquals(r.cells.lte.single().entry(), modem.lteLock.single())
        assertEquals(855, modem.nrLock!![1])

        engine.calling = true
        modem.log.clear()
        combos.lockTo(1, traits, { it }, r.cells); time.run()
        assertTrue(modem.log.none { "lock" in it && "set" in it })
    }

    /** Random runs with random stops, refused commands, lost connections and kills: the user's settings and locks always come back. */
    @Test
    fun whateverHappensTheSettingsComeBack() {
        for (seed in 1..400) {
            val r = kotlin.random.Random(seed)
            val t = FindersTest()
            val modem = t.modem
            modem.state = modem.state.copy(
                lteBands = listOf(modem.hw.lte, setOf(1, 3, 28), setOf(3)).random(r),
                nrNsaBands = listOf(modem.hw.nr, setOf(40)).random(r),
                nrMode = listOf(NrMode.BOTH, NrMode.NSA).random(r),
                ratMask = listOf(BandConstants.ALL_RAT_TYPES, setOf(RatType.LTE), setOf(RatType.LTE, RatType.NR)).random(r))
            if (r.nextInt(3) == 0) modem.lteLock = listOf(LteCellLockEntry(256, 1279))
            modem.nrLock = listOf(null, null, listOf(640704, 855, 30, 78), listOf(462270, null, 30, null)).random(r)
            modem.on = t.modem.lteCells[1]
            modem.followsLteLock = r.nextBoolean()
            val want = Triple(modem.state, modem.lteLock, modem.nrLock)
            val rate = listOf(0.0, 0.0, 0.02, 0.2).random(r)
            var broken = true
            modem.fail = { cmd ->
                if (!broken || r.nextDouble() >= rate) null
                else if (r.nextBoolean()) throw java.io.IOException("lost") else "refused $cmd"
            }
            var speed = SpeedFinder(t.engine, t.lock, t.scope)
            repeat(r.nextInt(1, 4)) {
                when (r.nextInt(3)) {
                    0 -> t.combos.scan(1, t.traits, t.bands)
                    1 -> t.combos.test(1, t.traits, List(3) { Combo(setOf(listOf(1, 3, 28).random(r)), listOf(emptySet(), setOf(40), setOf(40, 78)).random(r), main = t.modem.lteCells.random(r).let { LteCell(it.band, it.earfcn, it.pci, it.rsrp) }.takeIf { r.nextBoolean() }) }, 30)
                    else -> speed.start(SpeedFinder.Request(1, t.traits, t.bands, "", 100))
                }
                if (r.nextInt(3) > 0) {
                    val at = t.time.ms + r.nextLong(120_000)
                    t.time.run { t.time.ms >= at }
                    t.combos.stop(); speed.stop()
                }
                t.time.run()
                assertFalse("seed $seed still running", t.state.running || speed.state.value.running || t.lock.isLocked)
            }
            broken = false
            // The next start, if something was left.
            t.engine = FakeEngine(t.time, modem, t.context)
            speed = SpeedFinder(t.engine, t.lock, t.scope)
            if (1 in t.engine.interrupted.value) { speed.restoreInterrupted(1, t.traits); t.time.run() }
            assertEquals("seed $seed", want, Triple(modem.state, modem.lteLock, modem.nrLock))
            assertEquals("seed $seed", emptySet<Int>(), t.engine.interrupted.value)
        }
    }

    @Test
    fun theSpeedFinderStopsAndRestoresToo() {
        val f = SpeedFinder(engine, lock, scope)
        f.start(SpeedFinder.Request(1, traits, bands, "", 100))
        time.run { f.state.value.results.size == 2 }
        f.stop(); time.run()
        assertEquals(2, f.state.value.results.size)
        assertEquals(SpeedFinder.Stage.DONE, f.state.value.stage)
        assertUntouched()
        f.start(SpeedFinder.Request(1, traits, bands, "", 100))
        time.run()
        assertEquals(f.state.value.plan.size, f.state.value.results.size)
        assertNull(f.state.value.error)
        assertUntouched()
    }

    private fun servers(): SpeedEngine.Servers {
        var r: SpeedEngine.Servers? = null
        scope.launch { val c = engine.cellular(); r = engine.chooseServers(1, "", c) }
        time.run()
        return r!!
    }

    @Test
    fun silentDataIsConnectedAgain() {
        engine.reallyChoose = true
        modem.stuck = true
        val s = servers()
        assertEquals(SpeedEngine.SERVERS.size, s.urls.size)
        assertNull(s.noData)
        assertEquals(1, modem.log.count { "reattach" in it })
        assertUntouched()
        modem.log.clear()
        servers()
        assertEquals("not when it works", 0, modem.log.count { "reattach" in it })
    }

    @Test
    fun serversCountEvenIfTheCheckPagesDont() {
        engine.reallyChoose = true
        engine.checksBlocked = true
        val s = servers()
        assertEquals(SpeedEngine.SERVERS.size, s.urls.size)
        assertNull(s.noData)
    }

    @Test
    fun theReasonForNoDataIsTold() {
        engine.reallyChoose = true
        engine.checksBlocked = true; engine.serversUp = false
        assertEquals(SpeedEngine.NoData.SILENT, servers().noData)
        assertTrue("a wait has an end", time.ms < 90_000)
        modem.inReach = emptySet(); modem.pick()
        assertEquals(SpeedEngine.NoData.NOT_OFFERED, servers().noData)
        scan()
        assertEquals(SpeedFinder.RunError.NO_NETWORK, state.error)
        assertUntouched()
    }

    // ── Several cells ──

    private val b3 = PlanCell(Rat.LTE, 1450, 394, 3)
    private val b28 = PlanCell(Rat.LTE, 9260, 256, 28)
    private val b1 = PlanCell(Rat.LTE, 500, 159, 1)
    private val n78 = PlanCell(Rat.NR, 640704, 855, 78, 30)
    private val n40 = PlanCell(Rat.NR, 462270, null, 40, 30)

    @Test
    fun aPlanIsAppliedCheckedAndUndone() {
        val p = CellPlanner(engine, lock, scope)
        listOf(b3, b28, b1, n40, n78).forEach { c -> p.edit(1) { it.toggle(c) } }
        p.apply(1, traits, measurable = true); time.run()
        val s = p.state.value
        assertNull(s.error)
        assertTrue("${s.check}", s.check!!.together)
        assertEquals(listOf(LteCellLockEntry(394, 1450)), modem.lteLock)
        assertEquals("n40 has no PCI: its frequency", listOf(462270, null, 30, null), modem.nrLock)
        assertEquals(setOf(40, 77, 78), modem.state.nrNsaBands)

        p.edit(1) { it.primary(n78) }
        p.apply(1, traits, measurable = true); time.run()
        assertEquals(listOf(640704, 855, 30, 78), modem.nrLock)

        p.undo(1, traits); time.run()
        assertEquals("to before the first plan", stock, modem.state)
        assertEquals(emptyList<LteCellLockEntry>(), modem.lteLock)
        assertNull(modem.nrLock)
        assertEquals(28, modem.on!!.band)
        assertFalse(p.state.value.canUndo)
        assertUntouched()
    }

    @Test
    fun aPlanWithoutFourGLeavesFourGAlone() {
        modem.lteLock = listOf(LteCellLockEntry(394, 1450))
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(n78) }
        p.apply(1, traits, measurable = true); time.run()
        assertEquals(listOf(LteCellLockEntry(394, 1450)), modem.lteLock)
        assertEquals(stock.lteBands, modem.state.lteBands)
        p.undo(1, traits); time.run()
        assertEquals(listOf(LteCellLockEntry(394, 1450)), modem.lteLock)
        assertNull(modem.nrLock)
    }

    @Test
    fun undoDoesntOverrideWhatWasChosenSince() {
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3).toggle(n78) }
        p.apply(1, traits, measurable = true); time.run()
        combos.use(1, traits, Combo(setOf(1, 3), setOf(40))); time.run()
        assertNull("another choice of bands takes the 5G lock off", modem.nrLock)
        val chosen = modem.state
        p.undo(1, traits); time.run()
        assertEquals(chosen, modem.state)
        assertTrue(p.state.value.stale)
        assertFalse(p.state.value.canUndo)
    }

    @Test
    fun aScanAfterAPlanSeesEveryBandAndKeepsThePlan() {
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3).toggle(n78) }
        p.apply(1, traits, measurable = true); time.run()
        val planned = Triple(modem.state, modem.lteLock, modem.nrLock)
        scan()
        assertEquals(listOf(1, 3, 28), state.cells.map { it.band })
        assertEquals(setOf(40, 78), state.nrNsa)
        assertEquals(planned, Triple(modem.state, modem.lteLock, modem.nrLock))
    }

    @Test
    fun aRefusedPlanSaysSoAndCanBeUndone() {
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3).toggle(n78) }
        modem.fail = { if (it == "nr_cell_lock_pci_set") "not supported" else null }
        p.apply(1, traits, measurable = true); time.run()
        assertEquals("not supported", p.state.value.error)
        assertFalse(p.state.value.busy)
        p.undo(1, traits); time.run()
        assertUntouched()
        assertEquals(emptyList<LteCellLockEntry>(), modem.lteLock)
    }

    @Test
    fun closingTheAppWhileMovingToACellIsUndoneNextTime() {
        val p = CellPlanner(engine, lock, scope)
        modem.followsLteLock = false
        engine.canRestart = false
        p.edit(1) { it.toggle(b3).toggle(b28) }
        p.apply(1, traits, measurable = true)
        // The seconds in which the current band is taken away.
        time.run { modem.state.lteBands == setOf(3) }
        assertEquals("known to the next start", setOf(1), FakeEngine(time, modem, context).interrupted.value)
        time.run()
        assertEquals(setOf(3, 28), modem.state.lteBands)
        assertEquals(emptySet<Int>(), FakeEngine(time, modem, context).interrupted.value)
        assertFalse(p.state.value.check!!.together)
    }

    /** As on a OnePlus 15: locked to one cell, it kept going back to the stronger one of the same channel. */
    @Test
    fun aLockReadOnlyAtStartIsReachedByRestartingTheRadio() {
        modem.readsLockAtStart = true
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3).toggle(b28) }
        p.apply(1, traits, measurable = true); time.run()
        assertEquals(1, engine.restarts)
        assertEquals(394, modem.on!!.pci)
        assertNull(p.state.value.miss)
        assertTrue(p.state.value.check!!.together)

        val before = engine.restarts
        scan()
        combos.test(1, traits, allCombos(state.cells, state.nrNsa, state.nrSa, state.mains).take(6), 30); time.run()
        assertEquals("not for each test", before, engine.restarts)
    }

    @Test
    fun aPhoneThatStaysElsewhereIsNamed() {
        modem.followsLteLock = false
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3).toggle(b28) }
        p.apply(1, traits, measurable = true); time.run()
        val miss = p.state.value.miss!!
        assertEquals(b3, miss.want)
        assertEquals(modem.on!!.pci, miss.on.pci)
        assertFalse(miss.back)
        assertNull("another channel doesn't disturb it", miss.strongerBy)
    }

    private fun timed(p: CellPlanner, measurable: Boolean = true): Long {
        val t0 = time.ms
        p.apply(1, traits, measurable); time.run { !p.state.value.busy }
        return (time.ms - t0).also { time.run() }
    }

    @Test
    fun aCheckEndsAsSoonAsEveryCellIsInUse() {
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3).toggle(b28).toggle(n78) }
        assertTrue(timed(p) < 11_000)
        assertTrue(p.state.value.check!!.together)
        // Again, already there, and with the radio restart.
        assertTrue(timed(p) < 5_000)
        p.undo(1, traits); time.run()
        modem.readsLockAtStart = true
        assertTrue(timed(p) < 15_000)
        assertTrue(p.state.value.check!!.together)
    }

    @Test
    fun aLockNotFollowedIsReportedSoon() {
        modem.followsLteLock = false
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3).toggle(b28) }
        assertTrue(timed(p) < 20_000)
        assertEquals(28, p.state.value.miss!!.on.band)
        assertEquals("nothing was taken away for it", setOf(3, 28), modem.state.lteBands)
    }

    @Test
    fun aStoppedCheckKeepsTheCells() {
        // The network never adds B7, so the check would go on to its end.
        val b7 = PlanCell(Rat.LTE, 3100, 5, 7)
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3).toggle(b28).toggle(b7) }
        p.apply(1, traits, measurable = true)
        time.run { p.state.value.check?.status?.get(b28) == PlanStatus.ACTIVE }
        assertTrue(p.state.value.busy)
        assertEquals("shown while it runs", PlanStatus.ACTIVE, p.state.value.check!!.status[b3])
        p.skipCheck(); time.run()
        val s = p.state.value
        assertFalse(s.busy)
        assertTrue(s.skipped)
        assertFalse(s.noData)
        assertNull(s.error)
        assertEquals(listOf(LteCellLockEntry(394, 1450)), modem.lteLock)
        assertFalse(modem.traffic)
        p.undo(1, traits); time.run()
        assertEquals(stock, modem.state)
    }

    @Test
    fun nothingIsChangedDuringACall() {
        engine.calling = true
        val p = CellPlanner(engine, lock, scope)
        p.edit(1) { it.toggle(b3) }
        p.apply(1, traits, measurable = true); time.run()
        assertTrue(p.state.value.inCall)
        assertFalse(p.state.value.canUndo)
        scan()
        assertEquals(SpeedFinder.RunError.IN_CALL, state.error)
        assertTrue(modem.log.none { "_set" in it && "sim_set" !in it })
        assertEquals(0, engine.restarts)
        engine.calling = false
        p.edit(1) { it }
        assertFalse(p.state.value.inCall)
    }

    @org.junit.After
    fun end() = scope.cancel()
}
