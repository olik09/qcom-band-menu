package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.DiagClient
import dev.qcom.bandmenu.network.NetworkSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The signal guard on [FakeModem], polled as the service polls it. */
class SignalGuardTest {
    private val time = VirtualTime()
    private val context = FakeContext()
    private val modem = FakeModem(time, context)
    private val engine = FakeEngine(time, modem, context)
    private val stock = modem.state
    private val scope = CoroutineScope(SupervisorJob() + time)
    private var earfcnLock: Pair<Int, Int>? = null
    private val diag = object : DiagClient(context) {
        override fun earfcnLockGet(sim: Int) = earfcnLock
        override fun earfcnLock(sim: Int, earfcn: Int, band: Int): JSONObject { earfcnLock = null; return JSONObject().put("ok", true) }
    }
    private var testing = false
    private var simOff = false
    private var excused = false
    private val shown = mutableListOf<StockRestore.Report>()
    private val link = object : GuardLink {
        override val engine get() = this@SignalGuardTest.engine
        override val stock = StockRestore(modem, diag, time)
        override val lock = Mutex()
        override val busy get() = testing
        override suspend fun sample(sim: Int): NetworkSnapshot? = if (modem.unreadable) null else modem.snapshot()
        override suspend fun absent(sim: Int) = simOff
        override suspend fun show(report: StockRestore.Report) { shown += report }
        override suspend fun finished() {}
    }
    private val told = mutableListOf<Pair<Int, List<StockItem>>>()
    private val guard = SignalGuard({ time.ms }, { minutes }, { excused }, { sim, _, left -> told += sim to left })
    private var watched = setOf(1)
    private var minutes = SignalGuard.DEFAULT_MINUTES

    /** Polls for [minutes]; [every] overrides the service's pace. */
    private fun run(minutes: Double, every: Long? = null) {
        val end = time.ms + (minutes * 60_000).toLong()
        scope.launch {
            while (time.ms < end) {
                watched = watched - guard.check(watched, link)
                delay(every ?: if (guard.counting) 15_000 else 60_000)
            }
        }
        time.run()
    }

    /** Locked to B3 on one cell with n78 only, and an operator; then out of its reach. */
    private fun lockEverything() {
        modem.state = modem.state.copy(lteBands = setOf(3), nrNsaBands = setOf(78), nrMode = NrMode.NSA, ratMask = setOf(RatType.LTE, RatType.NR))
        modem.lteLock = listOf(LteCellLockEntry(394, 1450))
        modem.nrLock = listOf(640704, 855, 30, 78)
        modem.plmnLocked = true
        modem.pick()
    }
    private fun loseB3() { modem.inReach = setOf(1, 28); modem.pick() }
    private fun assertLocked() {
        assertEquals(setOf(3), modem.state.lteBands)
        assertEquals(1, modem.lteLock.size)
        assertTrue(told.isEmpty())
    }

    @Test
    fun fiveMinutesWithoutSignalRemoveEveryLock() {
        lockEverything()
        run(10.0)
        assertLocked()
        loseB3()
        run(4.9)
        assertLocked()
        run(2.0)
        assertEquals(stock, modem.state)
        assertTrue(modem.lteLock.isEmpty())
        assertNull(modem.nrLock)
        assertFalse(modem.plmnLocked)
        assertEquals("back on a cell it can reach", 28, modem.on!!.band)
        assertEquals(listOf(1 to emptyList<StockItem>()), told)
        assertEquals(1, shown.size)
        assertEquals("nothing to watch any more", emptySet<Int>(), watched)
    }

    /** As it happened: locked, driven out of reach, everything unlocked, and still no signal for a while. */
    @Test
    fun unlockingAlsoMakesTheModemSearchAgain() {
        lockEverything(); loseB3()
        modem.givesUp = true
        run(5.7)
        time.run()
        assertEquals(stock, modem.state)
        assertEquals(1, engine.restarts)
        assertEquals(28, modem.on!!.band)
    }

    @Test
    fun theRadioIsOnlyRestartedWhenThatCanHelp() {
        fun find(): Boolean { var r = false; scope.launch { r = engine.findSignal(1, 6_000) }; time.run(); return r }
        assertTrue(find())
        assertEquals("there is signal", 0, engine.restarts)
        modem.inReach = emptySet(); modem.pick()
        engine.simIn = false; assertFalse(find()); engine.simIn = true
        engine.calling = true; assertFalse(find()); engine.calling = false
        assertEquals("no SIM, or a call", 0, engine.restarts)
        assertFalse("nothing in reach", find())
        assertEquals(1, engine.restarts)
    }

    @Test
    fun theTimeCanBeChosenAndChangedWhileItCounts() {
        minutes = 30
        lockEverything(); loseB3()
        run(29.0)
        assertLocked()
        run(2.0)
        assertEquals(stock, modem.state)

        told.clear(); watched = setOf(1); minutes = 60; modem.inReach = setOf(1, 3, 28)
        lockEverything(); loseB3()
        run(3.0)
        assertLocked()
        minutes = 2
        run(0.5)
        assertEquals(stock, modem.state)
    }

    @Test
    fun whatCanBeTyped() {
        assertEquals(1, SignalGuard.parseMinutes("1"))
        assertEquals(180, SignalGuard.parseMinutes(" 180 "))
        assertEquals("Arabic digits", 15, SignalGuard.parseMinutes("\u0661\u0665"))
        for (bad in listOf("", "0", "-5", "181", "2.5", "abc", "99999999999")) assertNull(bad, SignalGuard.parseMinutes(bad))
    }

    @Test
    fun signalInBetweenStartsTheCountAgain() {
        lockEverything()
        loseB3(); run(4.0)
        modem.inReach = setOf(1, 3, 28); modem.pick(); run(1.0)
        loseB3(); run(4.0)
        assertLocked()
        run(2.5)
        assertEquals(stock, modem.state)
    }

    @Test
    fun flightModeCallsTestsAndASimThatIsOffDontCount() {
        lockEverything(); loseB3()
        excused = true; run(20.0); excused = false
        assertLocked()
        testing = true; run(20.0); testing = false
        assertLocked()
        simOff = true; run(20.0); simOff = false
        assertLocked()
        run(4.5)
        assertLocked()
        run(1.0)
        assertEquals(stock, modem.state)
    }

    @Test
    fun failedReadingsNeitherCountNorReset() {
        lockEverything()
        modem.unreadable = true
        run(30.0)
        assertLocked()
        modem.unreadable = false; loseB3()
        run(3.0)
        modem.unreadable = true; run(1.0); modem.unreadable = false
        run(1.5)
        assertEquals("a short gap doesn't start over", stock, modem.state)
    }

    @Test
    fun aLongGapStartsOver() {
        lockEverything(); loseB3()
        // The phone slept: nothing is known about the time in between.
        run(40.0, every = 10 * 60_000L)
        assertLocked()
    }

    @Test
    fun anEarfcnLockAloneIsFoundAndRemoved() {
        earfcnLock = 1450 to 3
        modem.inReach = emptySet(); modem.pick()
        run(6.0)
        assertNull(earfcnLock)
        assertEquals(1, told.size)
    }

    @Test
    fun nothingLockedMeansNothingIsTouched() {
        modem.inReach = emptySet(); modem.pick()
        run(12.0)
        assertTrue(modem.log.none { "_set" in it && "sim_set" !in it || "reset" in it || "clear" in it })
        assertTrue(told.isEmpty())
        assertEquals(emptySet<Int>(), watched)
    }

    @Test
    fun aLockThatCantBeRemovedIsToldOnce() {
        lockEverything(); loseB3()
        modem.inReach = emptySet()
        modem.fail = { if (it == "plmn_lock_clear") "refused" else null }
        run(40.0)
        assertEquals(listOf(1 to listOf(StockItem.PLMN_LOCK)), told)
        assertTrue("the rest is off", modem.lteLock.isEmpty() && modem.state == stock)
        assertEquals(setOf(1), watched)
    }

    @Test
    fun aBrokenConnectionIsTriedAgain() {
        lockEverything(); loseB3()
        modem.fail = { throw java.io.IOException("lost") }
        run(7.0)
        assertLocked()
        modem.fail = { null }
        run(6.0)
        assertEquals(stock, modem.state)
    }

    @Test
    fun settingsOfAnInterruptedTestArentPutBackLater() {
        lockEverything(); loseB3()
        engine.rememberMain(1, LteCellLockEntry(394, 1450))
        scope.launch { engine.save(engine.read(1)!!) }
        time.run()
        run(6.0)
        assertEquals(stock, modem.state)
        assertTrue(FakeEngine(time, modem, context).interrupted.value.isEmpty())
        assertEquals(SpeedEngine.Mains(), engine.mains(1))
    }

    @Test
    fun whichSimsHaveLocks() {
        val m = ModemState(sim1 = stock, sim2 = stock, hardware = modem.hw)
        assertEquals(emptySet<Int>(), lockedSims(m, emptySet()))
        assertEquals(setOf(2), lockedSims(m, setOf(2)))
        assertEquals("data-centric isn't a lock", emptySet<Int>(), lockedSims(m.copy(sim1 = stock.copy(usageMode = UsageMode.DATA)), emptySet()))
        assertEquals(setOf(1), lockedSims(m.copy(sim1 = stock.copy(lteBands = setOf(3))), emptySet()))
        assertEquals(setOf(1), lockedSims(m.copy(sim1CellLock = CellLockState(lte = LteCellLockState(true, listOf(LteCellLockEntry(1, 1450))))), emptySet()))
        assertEquals("no SIM 2", emptySet<Int>(), lockedSims(m.copy(sim2 = stock.copy(lteBands = setOf(3)), sim2Available = false), emptySet()))
        assertEquals("not read yet", emptySet<Int>(), lockedSims(m.copy(sim1 = SimState()), emptySet()))
    }
}
